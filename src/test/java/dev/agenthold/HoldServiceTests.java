package dev.agenthold;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import dev.agenthold.Hold.Status;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "provider.url=http://localhost:1")
class HoldServiceTests {

	static final List<Rule> ANYONE = List.of(new Rule(null, null, null, null));

	static final Caller BOT = new Caller("acme", "bot", false);

	@Autowired
	HoldService holds;

	@Autowired
	History history;

	@Autowired
	ExpiryJob expiryJob;

	@Autowired
	JdbcClient jdbc;

	@Test
	void parallelAuthorizationsNeverOverspend() throws Exception {
		Budget budget = holds.createBudget(BOT, "race", "INR", 10_000, Long.MAX_VALUE, ANYONE);

		List<Object> results = inParallel(1_000, i -> authorize(budget, "key-" + i, 100));

		assertThat(results).filteredOn(Hold.class::isInstance).hasSize(100);
		assertThat(results).filteredOn(r -> !(r instanceof Hold))
			.hasSize(900)
			.allSatisfy(r -> assertThat((Throwable) r).hasMessageContaining("Insufficient budget"));
		assertBalances(budget, 0, 10_000, 0);
		assertThat(history.check(BOT).problems()).isEmpty();
	}

	@Test
	void parallelRetriesWithOneKeyCreateOneHold() throws Exception {
		Budget budget = holds.createBudget(BOT, "retries", "INR", 10_000, Long.MAX_VALUE, ANYONE);

		List<Object> results = inParallel(50, i -> authorize(budget, "same-key", 100));

		assertThat(results).allSatisfy(r -> assertThat(r).isInstanceOf(Hold.class));
		assertThat(results).extracting(r -> ((Hold) r).id()).containsOnly(((Hold) results.getFirst()).id());
		assertBalances(budget, 9_900, 100, 0);
	}

	@Test
	void captureAndVoidRacingSettleTheHoldOnce() throws Exception {
		Budget budget = holds.createBudget(BOT, "settle", "INR", 1_000, Long.MAX_VALUE, ANYONE);
		UUID id = authorize(budget, "k", 400).id();

		inParallel(50, i -> i % 2 == 0 ? holds.capture(BOT, id) : holds.voidHold(BOT, id));

		// The provider is unreachable here, so a winning capture keeps the money held.
		if (holds.hold(BOT, id).status() == Status.VOIDED) {
			assertBalances(budget, 1_000, 0, 0);
		}
		else {
			assertBalances(budget, 600, 400, 0);
		}
	}

	@Test
	void reusingAKeyForADifferentRequestIsRejected() {
		Budget budget = holds.createBudget(BOT, "mismatch", "INR", 1_000, Long.MAX_VALUE, ANYONE);
		authorize(budget, "k", 100);

		assertThatThrownBy(() -> authorize(budget, "k", 200)).isInstanceOf(ResponseStatusException.class)
			.hasMessageContaining("different request");
		assertBalances(budget, 900, 100, 0);
	}

	@Test
	void overdueHoldCannotBeCapturedAndItsMoneyComesBack() {
		Budget budget = holds.createBudget(BOT, "expiry", "INR", 1_000, Long.MAX_VALUE, ANYONE);
		UUID id = authorize(budget, "k", 400).id();
		jdbc.sql("update hold set expires_at = now() - interval '1 second' where id = ?").param(id).update();

		assertThatThrownBy(() -> holds.capture(BOT, id)).hasMessageContaining("EXPIRED");

		expiryJob.releaseOverdueHolds();
		assertThat(holds.hold(BOT, id).status()).isEqualTo(Status.EXPIRED);
		assertBalances(budget, 1_000, 0, 0);
	}

	private Hold authorize(Budget budget, String key, long amount) {
		return holds.authorize(BOT, key,
				new HoldRequest(budget.id(), null, "refund", "order-91", amount, null));
	}

	/** Checks the stored balances and that replaying the ledger gives the same numbers. */
	private void assertBalances(Budget budget, long available, long held, long spent) {
		Budget now = holds.budget(BOT, budget.id());
		assertThat(List.of(now.available(), now.held(), now.spent())).containsExactly(available, held, spent);
		assertThat(List.of(ledger(budget, "AVAILABLE"), ledger(budget, "HELD"), ledger(budget, "SPENT")))
			.containsExactly(available, held, spent);
	}

	private long ledger(Budget budget, String account) {
		return jdbc.sql("""
				select coalesce(sum(case when credit_account = :account then amount else 0 end)
				     - sum(case when debit_account = :account then amount else 0 end), 0)
				from ledger_entry where budget_id = :id""")
			.param("account", account)
			.param("id", budget.id())
			.query(Long.class)
			.single();
	}

	private interface Call {

		Object run(int i) throws Exception;

	}

	/** Runs the calls at once and returns each result, or the exception it threw. */
	private static List<Object> inParallel(int count, Call call) throws Exception {
		try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
			var tasks = IntStream.range(0, count).<Callable<Object>>mapToObj(i -> () -> {
				try {
					return call.run(i);
				}
				catch (ResponseStatusException e) {
					return e;
				}
			}).toList();
			return pool.invokeAll(tasks).stream().map(f -> f.resultNow()).toList();
		}
	}

}
