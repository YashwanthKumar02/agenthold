package dev.agenthold;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.agenthold.FakeStripe.Fault;
import dev.agenthold.Hold.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.web.client.RestClient;

/** Refunds on a stand-in for Stripe. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = { "agenthold.provider=stripe", "stripe.api-key=sk_test_fake", "stripe.tenant=acme",
		"stripe.webhook-secret=whsec_test", "agenthold.undo-window=0s" })
@AutoConfigureMockMvc
class StripeFlowTests {

	static final List<Rule> ANYONE = List.of(new Rule(null, null, null, null));

	static final Caller BOT = new Caller("acme", "bot", false);

	static final FakeStripe stripe;

	static {
		try {
			stripe = new FakeStripe();
		}
		catch (IOException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	@DynamicPropertySource
	static void stripeUrl(DynamicPropertyRegistry registry) {
		registry.add("stripe.url", () -> stripe.url);
	}

	@Autowired
	HoldService holds;

	@Autowired
	RequestService requests;

	@Autowired
	Reconciler reconciler;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	MockMvcTester mvc;

	Budget budget;

	@BeforeEach
	void setUp() {
		stripe.fault = Fault.NONE;
		stripe.pageSize = 100;
		undoWindow(Duration.ZERO);
		budget = holds.createBudget(BOT, "refunds", "INR", 1_000, Long.MAX_VALUE, ANYONE);
	}

	@Test
	void personSeesThePaymentAndWhatWasAlreadyRefunded() {
		Hold hold = holds.hold(BOT, request(null));
		var context = requests.context(BOT, hold.id());
		assertThat(context.paymentUnavailable()).isFalse();
		assertThat(context.payment()).isEqualTo(new Connector.Payment(900, 250, "INR",
				java.time.OffsetDateTime.parse("2026-01-01T00:00:00Z"), "Order 91"));

		stripe.fault = Fault.DOWN;
		assertThat(requests.context(BOT, hold.id()).paymentUnavailable()).isTrue();
		stripe.fault = Fault.NONE;
	}

	@Test
	void refundsOnce() {
		UUID id = capture();
		awaitStatus(id, Status.CAPTURED);
		assertThat(refundsOf(id)).hasSize(1);
		assertSpent(400);
	}

	@Test
	void refusedRefundGivesTheMoneyBack() {
		stripe.fault = Fault.REFUSE;
		awaitStatus(capture(), Status.FAILED);
		assertSpent(0);
	}

	@Test
	void timeoutIsSettledByStripesMessage() {
		stripe.fault = Fault.SLOW_DONE;
		UUID id = capture();
		awaitStatus(id, Status.CAPTURE_UNKNOWN);
		await().until(() -> !refundsOf(id).isEmpty());

		assertThat(message("refund.created", id, "whsec_test", Instant.now())).isEqualTo(204);
		assertThat(holds.hold(BOT, id).status()).isEqualTo(Status.CAPTURED);
		assertThat(refundsOf(id)).hasSize(1);
	}

	@Test
	void refundThatNeverRanIsSentAgainWithTheSameKey() {
		UUID id = captureDuringAnOutage();

		makeOlder(id, "15 seconds");
		reconciler.resolveUnknown();
		assertThat(holds.hold(BOT, id).status()).as("too soon to be sure").isEqualTo(Status.CAPTURE_UNKNOWN);

		makeOlder(id, "3 minutes");
		reconciler.resolveUnknown();
		assertThat(holds.hold(BOT, id).status()).isEqualTo(Status.CAPTURED);
		assertThat(refundsOf(id)).hasSize(1);
	}

	@Test
	void refundIsNotSentAgainOnceStripeMayHaveForgottenTheKey() {
		UUID id = captureDuringAnOutage();

		makeOlder(id, "1 day");
		reconciler.resolveUnknown();
		assertThat(holds.hold(BOT, id).status()).isEqualTo(Status.FAILED);
		assertThat(refundsOf(id)).isEmpty();
	}

	@Test
	void refundThatFailsLaterGivesTheMoneyBack() {
		UUID id = capture();
		awaitStatus(id, Status.CAPTURED);
		refundsOf(id).getFirst().status = "failed";

		assertThat(message("refund.failed", id, "whsec_test", Instant.now())).isEqualTo(204);
		assertThat(message("refund.failed", id, "whsec_test", Instant.now())).as("sent twice").isEqualTo(204);
		assertThat(holds.hold(BOT, id).status()).isEqualTo(Status.FAILED);
		assertSpent(0);
	}

	@Test
	void auditFindsALateFailureEvenWithoutAMessage() {
		UUID first = capture();
		UUID second = capture();
		awaitStatus(first, Status.CAPTURED);
		awaitStatus(second, Status.CAPTURED);
		refundsOf(first).getFirst().status = "failed";
		stripe.pageSize = 1;

		makeOlder(first, "15 seconds");
		makeOlder(second, "15 seconds");
		reconciler.audit();
		assertThat(holds.hold(BOT, first).status()).isEqualTo(Status.FAILED);
		assertThat(holds.hold(BOT, second).status()).isEqualTo(Status.CAPTURED);
		assertThat(reconciler.mismatches(BOT)).extracting(Reconciler.Mismatch::holdId).doesNotContain(first, second);
	}

	@Test
	void refundWaitsForTheUndoWindowAndCanBeStoppedInIt() {
		undoWindow(Duration.ofSeconds(4));
		UUID stopped = capture();
		UUID kept = capture();
		await().during(Duration.ofSeconds(2)).until(() -> holds.hold(BOT, kept).status() == Status.CAPTURE_PENDING);

		assertThat(holds.undo(BOT, stopped).status()).isEqualTo(Status.VOIDED);
		awaitStatus(kept, Status.CAPTURED);
		await().during(Duration.ofSeconds(2)).until(() -> refundsOf(stopped).isEmpty());
		assertSpent(400);
	}

	@Test
	void finishedRefundCannotBeUndoneButTheRestOfItsTaskIs() {
		String task = "task-" + UUID.randomUUID();
		UUID finished = request(task);
		holds.capture(BOT, finished);
		awaitStatus(finished, Status.CAPTURED);
		UUID open = request(task);

		assertThatThrownBy(() -> holds.undo(BOT, finished)).hasMessageContaining("cannot be taken back");
		assertThat(requests.undoTask(BOT, task)).extracting(Hold::id, Hold::status)
			.containsExactly(tuple(open, Status.VOIDED), tuple(finished, Status.CAPTURED));
		assertSpent(400);
	}

	@Test
	void undoAskedForWhileTheResultIsUnknownStopsTheRetry() {
		UUID id = captureDuringAnOutage();

		holds.undo(BOT, id);
		makeOlder(id, "3 minutes");
		reconciler.resolveUnknown();
		assertThat(holds.hold(BOT, id).status()).isEqualTo(Status.FAILED);
		assertThat(refundsOf(id)).isEmpty();
	}

	@Test
	void forgedOldAndUnknownMessagesChangeNothing() {
		stripe.fault = Fault.DOWN;
		UUID id = capture();
		awaitStatus(id, Status.CAPTURE_UNKNOWN);

		assertThat(message("refund.created", id, "whsec_wrong", Instant.now())).isEqualTo(400);
		assertThat(message("refund.created", id, "whsec_test", Instant.now().minusSeconds(600))).isEqualTo(400);
		assertThat(mvc.post().uri("/webhooks/stripe").content("{}")).hasStatus(400);
		assertThat(message("refund.created", UUID.randomUUID(), "whsec_test", Instant.now())).isEqualTo(204);
		assertThat(message("charge.updated", id, "whsec_test", Instant.now())).isEqualTo(204);
		assertThat(holds.hold(BOT, id).status()).isEqualTo(Status.CAPTURE_UNKNOWN);
	}

	@Test
	void requestsStripeCouldNeverCarryOutAreTurnedAwayBeforeAnythingIsHeld() {
		assertRejected(BOT, budget, "payout", "pi_inr", 400, "only action");
		assertRejected(BOT, budget, "refund", "pi_inr/../../customers", 400, "payment id");
		assertRejected(BOT, budget, "refund", "pi_missing", 400, "no payment");
		assertRejected(BOT, budget, "refund", "pi_usd", 400, "USD but the budget is in INR");
		assertRejected(BOT, budget, "refund", "pi_inr", 901, "larger than the payment");
		Caller stranger = new Caller("globex", "bot", false);
		assertRejected(stranger, holds.createBudget(stranger, "theirs", "INR", 1_000, 0, ANYONE), "refund", "pi_inr", 400,
				"no Stripe account");
		assertThat(holds.budget(BOT, budget.id()).held()).isZero();
	}

	@Test
	void liveKeysAreRefused() {
		assertThatThrownBy(() -> new StripeConnector(RestClient.builder(), stripe.url, "sk_live_x", "acme"))
			.hasMessageContaining("test key");
	}

	private void assertRejected(Caller caller, Budget from, String action, String target, long amount, String reason) {
		assertThatThrownBy(() -> requests.request(caller, UUID.randomUUID().toString(),
				new HoldRequest(from.id(), null, action, target, amount, null)))
			.hasMessageContaining(reason);
	}

	private UUID capture() {
		UUID id = request(null);
		holds.capture(BOT, id);
		return id;
	}

	/** UNKNOWN is set before the call, so also wait until the call was made. */
	private UUID captureDuringAnOutage() {
		stripe.fault = Fault.DOWN;
		UUID id = capture();
		await().until(() -> stripe.lost.contains(id.toString()));
		stripe.fault = Fault.NONE;
		assertThat(holds.hold(BOT, id).status()).isEqualTo(Status.CAPTURE_UNKNOWN);
		return id;
	}

	private UUID request(String task) {
		return requests
			.request(BOT, UUID.randomUUID().toString(), new HoldRequest(budget.id(), task, "refund", "pi_inr", 400, null))
			.id();
	}

	private void undoWindow(Duration window) {
		ReflectionTestUtils.setField(AopTestUtils.<HoldService>getTargetObject(holds), "undoWindow", window);
	}

	private int message(String type, UUID hold, String secret, Instant sent) {
		byte[] body = """
				{"type":"%s","data":{"object":{"metadata":{"agenthold_hold":"%s"}}}}""".formatted(type, hold)
			.getBytes(StandardCharsets.UTF_8);
		String time = Long.toString(sent.getEpochSecond());
		return mvc.post()
			.uri("/webhooks/stripe")
			.header("Stripe-Signature", "t=%s,v1=%s".formatted(time, StripeWebhook.signature(body, time, secret)))
			.content(body)
			.exchange()
			.getResponse()
			.getStatus();
	}

	private List<FakeStripe.Refund> refundsOf(UUID hold) {
		return stripe.refunds.stream()
			.filter(r -> hold.toString().equals(r.form.get("metadata[agenthold_hold]")))
			.toList();
	}

	private void awaitStatus(UUID id, Status status) {
		await().atMost(Duration.ofSeconds(20)).until(() -> holds.hold(BOT, id).status() == status);
	}

	private void makeOlder(UUID id, String age) {
		jdbc.sql("update hold set updated_at = now() - cast(? as interval) where id = ?").params(age, id).update();
	}

	private void assertSpent(long spent) {
		Budget now = holds.budget(BOT, budget.id());
		assertThat(List.of(now.available(), now.held(), now.spent())).containsExactly(1_000 - spent, 0L, spent);
	}

}
