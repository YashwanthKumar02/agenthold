package dev.agenthold;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "provider.url=http://localhost:1")
class HistoryTests {

	static final List<Rule> ANYONE = List.of(new Rule(null, null, null, null));

	/** A tenant for each test, so that one test's damage is not seen by another. */
	final String tenant = "t-" + UUID.randomUUID();

	final Caller admin = new Caller(tenant, "asha", true);

	final Caller bot = new Caller(tenant, "bot", false);

	@Autowired
	HoldService holds;

	@Autowired
	RuleService rules;

	@Autowired
	History history;

	@Autowired
	JdbcClient jdbc;

	Budget budget;

	@BeforeEach
	void setUp() {
		budget = holds.createBudget(admin, "refunds", "INR", 10_000, 500, ANYONE);
	}

	@Test
	void saysWhoDidWhat() {
		Hold small = ask("small", 100, "Late");
		holds.capture(bot, small.id());
		Hold large = ask("large", 600, "Broken");
		holds.approve(admin, large.id());
		holds.deny(admin, ask("other", 700, null).id());
		holds.topUp(admin, budget.id(), "k", 50);
		holds.topUp(admin, budget.id(), "k", 50);
		holds.closeBudget(admin, budget.id());
		holds.closeBudget(admin, budget.id());
		jdbc.sql("update hold set expires_at = now() - interval '1 second' where id = ?").param(large.id()).update();
		holds.expire(large.id());

		assertThat(history.search(admin, "", Long.MAX_VALUE, 50).reversed())
			.extracting(e -> e.actor() + " " + e.event() + " " + e.target())
			.containsExactly("asha BUDGET_CREATED null", "asha RULES_CHANGED null", "bot ALLOWED small",
					"bot CAPTURE_PENDING small", "bot REQUESTED large", "asha APPROVED large", "bot REQUESTED other",
					"asha DENIED other", "asha TOPPED_UP null", "asha BUDGET_CLOSED null", "null EXPIRED large");
		assertThat(history.check(admin)).isEqualTo(new History.Check(11, List.of()));
	}

	@Test
	void retryWithAnotherReasonIsTheSameRequest() {
		Hold first = ask("same", 100, "It broke");
		var again = new HoldRequest(budget.id(), null, "refund", "same", 100, "It was broken");
		assertThat(holds.authorize(bot, "same", again).id()).isEqualTo(first.id());
		assertThat(history.search(admin, "same", Long.MAX_VALUE, 50)).hasSize(1);
	}

	@Test
	void searchTakesTextLiterallyAndPages() {
		ask("a_b", 1, "100% broken");
		ask("axb", 1, "fine");
		assertThat(history.search(admin, "a_b", Long.MAX_VALUE, 50)).hasSize(1);
		assertThat(history.search(admin, "0% BRO", Long.MAX_VALUE, 50)).hasSize(1);
		assertThat(history.search(admin, "\\", Long.MAX_VALUE, 50)).isEmpty();
		var newest = history.search(admin, "", Long.MAX_VALUE, 3);
		var next = history.search(admin, "", newest.getLast().id(), 3);
		assertThat(newest).extracting(History.Entry::seq).containsExactly(4L, 3L, 2L);
		assertThat(next).extracting(History.Entry::seq).containsExactly(1L);
		assertThat(history.search(new Caller("someone-else", "x", true), "", Long.MAX_VALUE, 50)).isEmpty();
	}

	@Test
	void everyKindOfEditIsFound() {
		List<String> edits = List.of("update history set amount = 1 where budget_id = ? and seq = 3",
				"update history set actor = 'nobody' where budget_id = ? and seq = 4",
				"update history set created_at = created_at - interval '1 day' where budget_id = ? and seq = 1",
				"update history set target = null, detail = target where budget_id = ? and seq = 3",
				"update history set tenant_id = 'elsewhere' where budget_id = ? and seq = 3",
				"delete from history where budget_id = ? and seq = 2",
				"delete from history where budget_id = ? and seq = 4", "delete from history where budget_id = ?",
				"update history set seq = -seq where budget_id = ? and seq in (3, 4)",
				"update budget set history_seq = 3 where id = ?");
		for (int i = 0; i < edits.size(); i++) {
			Caller owner = new Caller(tenant + i, "asha", true);
			Budget edited = holds.createBudget(owner, "b", "INR", 1_000, 500, ANYONE);
			for (String target : List.of("one", "two")) {
				holds.authorize(owner, target, new HoldRequest(edited.id(), null, "refund", target, 10, "why"));
			}
			assertThat(history.check(owner).problems()).isEmpty();
			jdbc.sql(edits.get(i)).param(edited.id()).update();
			assertThat(history.check(owner).problems()).as(edits.get(i)).hasSize(1);
		}
	}

	@Test
	void changesAtTheSameMomentKeepTheChainWhole() throws Exception {
		List<UUID> waiting = IntStream.range(0, 30).mapToObj(i -> ask("w" + i, 1, null).id()).toList();
		try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
			var tasks = IntStream.range(0, 120).<Callable<Object>>mapToObj(i -> () -> switch (i % 4) {
				case 0 -> ask("n" + i, 1, null);
				case 1 -> holds.capture(bot, waiting.get(i / 4));
				case 2 -> holds.topUp(admin, budget.id(), "t" + i, 1);
				default -> {
					rules.replace(admin, budget.id(), ANYONE);
					yield null;
				}
			}).toList();
			for (var result : pool.invokeAll(tasks)) {
				result.get(); // Throws if Postgres stopped one of them because of a deadlock.
			}
		}
		// Captures may already have finished in the background, which adds entries.
		var check = history.check(admin);
		assertThat(check.problems()).isEmpty();
		assertThat(check.entries()).isGreaterThanOrEqualTo(2 + 30 + 120);
	}

	@Test
	void spreadsheetsDoNotRunAgentsText() {
		assertThat(HistoryController.cell("=HYPERLINK(\"http://x\")")).isEqualTo("\"'=HYPERLINK(\"\"http://x\"\")\"");
		assertThat(List.of("+1", "-1", "@a", "\t=1")).allSatisfy(t -> assertThat(HistoryController.cell(t)).startsWith("\"'"));
		assertThat(HistoryController.cell("a,\nb")).isEqualTo("\"a,\nb\"");
		assertThat(HistoryController.cell(null)).isEqualTo("\"\"");
	}

	@Test
	void publicKeyIsOnlyForDevelopment() {
		String dev = "dev-only-history-key";
		new History(jdbc, dev, "http://localhost:8180/realms/agenthold");
		new History(jdbc, "a-real-secret-of-my-own", "https://login.example.com");
		assertThatThrownBy(() -> new History(jdbc, dev, "https://login.example.com")).hasMessageContaining("public");
		assertThatThrownBy(() -> new History(jdbc, "short", "http://localhost:8180")).hasMessageContaining("16");
	}

	private Hold ask(String target, long amount, String reason) {
		return holds.authorize(bot, target, new HoldRequest(budget.id(), null, "refund", target, amount, reason));
	}

}
