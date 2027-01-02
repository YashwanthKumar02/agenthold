package dev.agenthold;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import dev.agenthold.Hold.Status;
import dev.agenthold.Rule.Reason;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "provider.url=http://localhost:1")
class RuleTests {

	static final Caller ADMIN = new Caller("acme", "asha", true);

	static final Caller BOT = new Caller("acme", "bot", false);

	static final Caller OTHER = new Caller("acme", "other-bot", false);

	@Autowired
	HoldService holds;

	@Autowired
	RuleService rules;

	@Autowired
	JdbcClient jdbc;

	@Test
	void budgetWithoutRulesIsClosedToEveryAgent() {
		Budget budget = budget();
		assertThat(holds.budgets(BOT)).extracting(Budget::id).doesNotContain(budget.id());
		assertThatThrownBy(() -> spend(BOT, budget, "refund", 1)).hasMessageContaining("Budget not found");
		assertThat(holds.budgets(ADMIN)).extracting(Budget::id).contains(budget.id());
	}

	@Test
	void ruleNamesTheAgentAndTheAction() {
		Budget budget = budget(new Rule("bot", "refund", null, null));
		spend(BOT, budget, "refund", 10);
		assertThatThrownBy(() -> spend(BOT, budget, "payout", 10)).hasMessageContaining("No rule lets you");
		assertThatThrownBy(() -> spend(OTHER, budget, "refund", 10)).hasMessageContaining("not found");
	}

	@Test
	void strictestMatchingLimitWinsAndARefusalHoldsNothing() {
		Budget budget = budget(new Rule(null, null, 500L, null), new Rule("bot", null, 100L, null));
		spend(OTHER, budget, "refund", 500);
		spend(BOT, budget, "refund", 100);
		assertThatThrownBy(() -> spend(BOT, budget, "refund", 101)).hasMessageContaining("at most 100 at once");
		assertThat(holds.budget(ADMIN, budget.id()).held()).isEqualTo(600);
	}

	@Test
	void dailyLimitCountsEachAgentAndForgetsReleasedAndOldMoney() {
		Budget budget = budget(new Rule(null, "refund", null, 300L), new Rule(null, "credit", null, null));
		Hold first = spend(BOT, budget, "refund", 200);
		spend(BOT, budget, "credit", 900);
		spend(OTHER, budget, "refund", 300);
		assertThatThrownBy(() -> spend(BOT, budget, "refund", 101)).hasMessageContaining("at most 300 in 24 hours");

		holds.voidHold(BOT, first.id());
		Hold second = spend(BOT, budget, "refund", 300);
		assertThatThrownBy(() -> spend(BOT, budget, "refund", 1)).hasMessageContaining("24 hours");
		makeOlder(second, 25);
		spend(BOT, budget, "refund", 300);
	}

	@Test
	void parallelRequestsCannotShareOneDailyLimit() throws Exception {
		Budget budget = budget(new Rule(null, null, null, 500L));
		try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
			IntStream.range(0, 50).forEach(i -> pool.submit(() -> spend(BOT, budget, "refund", 100)));
		}
		assertThat(holds.budget(ADMIN, budget.id()).held()).isEqualTo(500);
	}

	@Test
	void trialAgreesWithWhatTheRulesDoForReal() {
		List<Rule> proposed = List.of(new Rule(null, "refund", 400L, 600L), new Rule("other-bot", "credit", null, null));
		Budget open = budget(new Rule(null, null, null, null));
		Budget strict = budget(proposed.toArray(Rule[]::new));
		long expectedAmount = 0;
		int expected = 0;
		int checked = 0;
		for (Caller agent : List.of(BOT, OTHER)) {
			for (String action : List.of("refund", "credit")) {
				for (long amount : new long[] { 300, 500, 200, 150, 100 }) {
					spend(agent, open, action, amount);
					checked++;
					try {
						spend(agent, strict, action, amount);
					}
					catch (ResponseStatusException refused) {
						expected++;
						expectedAmount += amount;
					}
				}
			}
		}

		var trial = rules.tryOn(open.id(), proposed, 30);
		assertThat(trial.checked()).isEqualTo(checked);
		assertThat(trial.blocked()).isEqualTo(expected).isPositive();
		assertThat(trial.blockedAmount()).isEqualTo(expectedAmount);
		assertThat(trial.complete()).isTrue();
		assertThat(trial.examples()).extracting(b -> b.refusal().reason()).contains(Reason.values());
		assertThat(rules.rules(open.id())).as("a trial changes nothing").hasSize(1);
	}

	@Test
	void trialUsesTheDayBeforeItsPeriodOnlyForTotals() {
		Budget budget = budget(new Rule(null, null, null, null));
		makeOlder(spend(BOT, budget, "refund", 300), 25);
		makeOlder(spend(BOT, budget, "refund", 300), 10);

		var daily = List.of(new Rule(null, null, null, 400L));
		assertThat(rules.tryOn(budget.id(), daily, 1)).extracting(t -> t.checked(), t -> t.blocked())
			.containsExactly(1, 1);
	}

	@Test
	void topUpCountsOnceHoweverOftenItIsSent() throws Exception {
		Budget budget = budget(new Rule(null, null, null, null));
		try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
			IntStream.range(0, 20).forEach(i -> pool.submit(() -> holds.topUp(ADMIN, budget.id(), "k", 500)));
		}
		assertThat(holds.budget(ADMIN, budget.id()).available()).isEqualTo(10_500);
		assertThatThrownBy(() -> holds.topUp(ADMIN, budget.id(), "k", 501)).hasMessageContaining("different request");
		assertThatThrownBy(() -> holds.topUp(new Caller("globex", "gita", true), budget.id(), "x", 1))
			.hasMessageContaining("not found");
	}

	@Test
	void closedBudgetTakesNothingNewButFinishesWhatItHas() {
		Budget budget = budget(new Rule(null, null, null, null));
		Hold hold = spend(BOT, budget, "refund", 100);
		assertThatThrownBy(() -> holds.closeBudget(new Caller("globex", "gita", true), budget.id()))
			.hasMessageContaining("not found");
		assertThat(holds.budget(ADMIN, budget.id()).closed()).isFalse();
		holds.closeBudget(ADMIN, budget.id());

		assertThat(holds.budgets(BOT)).extracting(Budget::id).doesNotContain(budget.id());
		assertThatThrownBy(() -> spend(BOT, budget, "refund", 1)).hasMessageContaining("closed");
		assertThatThrownBy(() -> holds.topUp(ADMIN, budget.id(), "k", 1)).hasMessageContaining("closed");
		assertThat(holds.capture(BOT, hold.id()).status()).isEqualTo(Status.CAPTURE_PENDING);
	}

	private Budget budget(Rule... allowed) {
		return holds.createBudget(ADMIN, "rules", "INR", 10_000, Long.MAX_VALUE, List.of(allowed));
	}

	private Hold spend(Caller agent, Budget budget, String action, long amount) {
		return holds.authorize(agent, UUID.randomUUID().toString(),
				new HoldRequest(budget.id(), null, action, "order-91", amount, null));
	}

	private void makeOlder(Hold hold, int hours) {
		jdbc.sql("update hold set created_at = created_at - make_interval(hours => ?) where id = ?")
			.params(hours, hold.id())
			.update();
	}

}
