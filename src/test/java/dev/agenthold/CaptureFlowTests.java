package dev.agenthold;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import dev.agenthold.FakeProvider.Fault;
import dev.agenthold.Hold.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The whole path: capture, outbox, Kafka, worker, provider, reconciler. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class CaptureFlowTests {

	static final Caller BOT = new Caller("acme", "bot", false);

	static final FakeProvider provider;

	static {
		try {
			provider = new FakeProvider(0);
		}
		catch (IOException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	@DynamicPropertySource
	static void providerUrl(DynamicPropertyRegistry registry) {
		registry.add("provider.url", () -> "http://localhost:" + provider.port);
	}

	@Autowired
	HoldService holds;

	@Autowired
	Reconciler reconciler;

	@Autowired
	KafkaTemplate<String, String> kafka;

	@Autowired
	JdbcClient jdbc;

	Budget budget;

	@BeforeEach
	void setUp() {
		provider.fault = Fault.NONE;
		budget = holds.createBudget(BOT, "flow", "INR", 1_000, Long.MAX_VALUE);
	}

	@Test
	void captureRunsTheActionThenUndoReversesIt() {
		UUID id = capture(null);
		awaitStatus(id, Status.CAPTURED);
		assertBalances(600, 0, 400);

		holds.undo(BOT, id);
		awaitStatus(id, Status.REVERSED);
		assertBalances(1_000, 0, 0);
		assertThat(sentToProvider(id)).containsExactly("EXECUTE", "REVERSE");
	}

	@Test
	void refusedActionGivesTheMoneyBack() {
		provider.fault = Fault.REFUSE;
		awaitStatus(capture(null), Status.FAILED);
		assertBalances(1_000, 0, 0);
	}

	@Test
	void timeoutAfterTheActionRanIsSettledWithoutPayingTwice() {
		provider.fault = Fault.SLOW_DONE;
		UUID id = capture(null);
		awaitTimedOut(id);
		assertBalances(600, 400, 0);

		// Even repeated Kafka messages must not start it again.
		kafka.send(OutboxRelay.TOPIC, id.toString(), id.toString()).join();
		kafka.send(OutboxRelay.TOPIC, id.toString(), id.toString()).join();

		makeOlder(id, "15 seconds");
		reconciler.resolveUnknown();
		assertThat(holds.hold(BOT, id).status()).isEqualTo(Status.CAPTURED);
		assertBalances(600, 0, 400);
		kafka.send(OutboxRelay.TOPIC, id.toString(), id.toString()).join();
		await().during(Duration.ofSeconds(2)).until(() -> sentToProvider(id).equals(List.of("EXECUTE")));
	}

	@Test
	void timeoutWhereNothingRanKeepsTheMoneyHeldUntilWeAreSure() {
		provider.fault = Fault.SLOW_LOST;
		UUID id = capture(null);
		awaitTimedOut(id);

		makeOlder(id, "15 seconds");
		reconciler.resolveUnknown();
		assertThat(holds.hold(BOT, id).status()).isEqualTo(Status.CAPTURE_UNKNOWN);
		assertBalances(600, 400, 0);

		makeOlder(id, "3 minutes");
		reconciler.resolveUnknown();
		assertThat(holds.hold(BOT, id).status()).isEqualTo(Status.FAILED);
		assertBalances(1_000, 0, 0);
	}

	@Test
	void undoingATaskHandlesEveryStepWhateverItsState() {
		String task = "task-" + UUID.randomUUID();
		UUID done = capture(task, 100);
		awaitStatus(done, Status.CAPTURED);
		provider.fault = Fault.SLOW_DONE;
		UUID unclear = capture(task, 200);
		awaitTimedOut(unclear);
		provider.fault = Fault.NONE;
		UUID open = authorize(task, 300);

		holds.taskHolds(BOT, task).forEach(id -> holds.undo(BOT, id));

		assertThat(holds.hold(BOT, open).status()).isEqualTo(Status.VOIDED);
		awaitStatus(done, Status.REVERSED);
		assertThat(holds.hold(BOT, unclear).status()).isEqualTo(Status.CAPTURE_UNKNOWN);
		makeOlder(unclear, "15 seconds");
		reconciler.resolveUnknown();
		awaitStatus(unclear, Status.REVERSED);
		assertBalances(1_000, 0, 0);
	}

	@Test
	void auditReportsDuplicatesAndLiesButNotHonestCaptures() {
		UUID honest = capture(null, 100);
		awaitStatus(honest, Status.CAPTURED);
		provider.fault = Fault.DUPLICATE;
		UUID duplicate = capture(null, 100);
		awaitStatus(duplicate, Status.CAPTURED);
		provider.fault = Fault.LIE;
		UUID lie = capture(null, 100);
		awaitStatus(lie, Status.CAPTURED);

		List.of(honest, duplicate, lie).forEach(id -> makeOlder(id, "15 seconds"));
		reconciler.audit();
		reconciler.audit();

		assertThat(reconciler.mismatches(BOT)).extracting(Reconciler.Mismatch::holdId)
			.doesNotContain(honest)
			.containsOnlyOnce(duplicate, lie);
	}

	@Test
	void pendingHoldWhoseMessageWasLostIsQueuedAgain() {
		UUID id = authorize(null, 400);
		jdbc.sql("update hold set status = 'CAPTURE_PENDING' where id = ?").param(id).update();
		makeOlder(id, "3 minutes");

		reconciler.requeueStuck();
		awaitStatus(id, Status.CAPTURED);
	}

	private UUID authorize(String task, long amount) {
		return holds
			.authorize(BOT, UUID.randomUUID().toString(),
					new HoldRequest(budget.id(), task, "refund", "order 91 & co", amount))
			.id();
	}

	private UUID capture(String task) {
		return capture(task, 400);
	}

	private UUID capture(String task, long amount) {
		UUID id = authorize(task, amount);
		holds.capture(BOT, id);
		return id;
	}

	private void awaitStatus(UUID id, Status status) {
		await().atMost(Duration.ofSeconds(20)).until(() -> holds.hold(BOT, id).status() == status);
	}

	/** UNKNOWN is set before the call, so also wait past the 2 second timeout. */
	private void awaitTimedOut(UUID id) {
		awaitStatus(id, Status.CAPTURE_UNKNOWN);
		await().during(Duration.ofSeconds(3))
			.atMost(Duration.ofSeconds(5))
			.until(() -> holds.hold(BOT, id).status() == Status.CAPTURE_UNKNOWN);
	}

	private void makeOlder(UUID id, String age) {
		jdbc.sql("update hold set updated_at = now() - cast(? as interval) where id = ?").params(age, id).update();
	}

	private List<String> sentToProvider(UUID id) {
		return provider.transactions.stream()
			.filter(t -> t.reference().equals(id.toString()))
			.map(FakeProvider.Transaction::kind)
			.toList();
	}

	private void assertBalances(long available, long held, long spent) {
		Budget now = holds.budget(BOT, budget.id());
		assertThat(List.of(now.available(), now.held(), now.spent())).containsExactly(available, held, spent);
	}

}
