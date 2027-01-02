package dev.agenthold;

import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import dev.agenthold.Hold.Status;
import dev.agenthold.Rule.Refusal;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Callers check that the budget belongs to the caller's tenant. */
@Service
class RuleService {

	private static final int MAX_TRIAL_HOLDS = 10_000;

	private static final int MAX_EXAMPLES = 50;

	record Blocked(UUID holdId, String agentId, String action, String target, long amount, OffsetDateTime at,
			Refusal refusal) {
	}

	/** Not complete means there were too many requests, and only the newest were tried. */
	record Trial(int checked, int blocked, long blockedAmount, boolean complete, List<Blocked> examples) {
	}

	private record Past(UUID id, String agentId, String action, String target, long amount, Status status,
			OffsetDateTime createdAt) {
	}

	private final JdbcClient jdbc;

	private final History history;

	RuleService(JdbcClient jdbc, History history) {
		this.jdbc = jdbc;
		this.history = history;
	}

	List<Rule> rules(UUID budgetId) {
		return jdbc.sql("select agent, action, max_amount, daily_limit from budget_rule where budget_id = ? order by id")
			.param(budgetId)
			.query(Rule.class)
			.list();
	}

	@Transactional
	void replace(Caller caller, UUID budgetId, List<Rule> rules) {
		// Takes turns with requests and with other admins, so nobody ever sees half of a change.
		String currency = jdbc.sql("select currency from budget where id = ? for no key update")
			.param(budgetId)
			.query(String.class)
			.single();
		jdbc.sql("delete from budget_rule where budget_id = ?").param(budgetId).update();
		for (Rule rule : rules) {
			jdbc.sql("insert into budget_rule (budget_id, agent, action, max_amount, daily_limit) values (?, ?, ?, ?, ?)")
				.params(budgetId, rule.agent(), rule.action(), rule.maxAmount(), rule.dailyLimit())
				.update();
		}
		history.add(budgetId, caller.name(), "RULES_CHANGED", null, null, rules.isEmpty() ? "No agent can use it"
				: rules.stream().map(rule -> rule.text(currency)).collect(Collectors.joining("; ")));
	}

	/** Call while the budget row is locked and the hold is stored. Otherwise two requests could share one limit. */
	Optional<Refusal> refusal(Hold hold) {
		return Rule.refusal(rules(hold.budgetId()), hold.agentId(), hold.action(), hold.amount(),
				rule -> jdbc.sql("""
						select coalesce(sum(amount), 0) from hold
						where budget_id = :budget and agent_id = :agent and created_at > now() - interval '24 hours'
						  and (cast(:action as text) is null or action = :action) and status not in (:released)""")
					.param("budget", hold.budgetId())
					.param("agent", hold.agentId())
					.param("action", rule.action())
					.param("released", Status.RELEASED.stream().map(Status::name).toList())
					.query(Long.class)
					.single());
	}

	/**
	 * What these rules would have done to past requests. It counts only money that was not released in the end, so
	 * a daily limit can differ slightly from the real day. Requests that were refused at the time are not stored.
	 */
	Trial tryOn(UUID budgetId, List<Rule> rules, int days) {
		// One day more than asked, so that the first day's totals are right.
		List<Past> past = jdbc.sql("""
				select id, agent_id, action, target, amount, status, created_at from hold
				where budget_id = ? and created_at > now() - make_interval(days => ?)
				order by created_at desc limit ?""")
			.params(budgetId, days + 1, MAX_TRIAL_HOLDS + 1)
			.query(Past.class)
			.list();
		boolean complete = past.size() <= MAX_TRIAL_HOLDS;
		OffsetDateTime start = OffsetDateTime.now().minusDays(days);
		Map<Rule, Map<String, Day>> totals = new HashMap<>();
		List<Blocked> blocked = new ArrayList<>();
		int checked = 0;
		long blockedAmount = 0;
		for (Past hold : past.reversed()) {
			var refusal = Rule.refusal(rules, hold.agentId(), hold.action(), hold.amount(),
					rule -> day(totals, rule, hold).total(hold.createdAt()) + hold.amount());
			if (refusal.isEmpty() && !Status.RELEASED.contains(hold.status())) {
				rules.stream()
					.distinct()
					.filter(rule -> rule.matches(hold.agentId(), hold.action()))
					.forEach(rule -> day(totals, rule, hold).holds.add(hold));
			}
			if (hold.createdAt().isBefore(start)) {
				continue;
			}
			checked++;
			if (refusal.isPresent()) {
				blockedAmount += hold.amount();
				blocked.add(new Blocked(hold.id(), hold.agentId(), hold.action(), hold.target(), hold.amount(),
						hold.createdAt(), refusal.get()));
			}
		}
		return new Trial(checked, blocked.size(), blockedAmount, complete,
				blocked.reversed().stream().limit(MAX_EXAMPLES).toList());
	}

	private static Day day(Map<Rule, Map<String, Day>> totals, Rule rule, Past hold) {
		return totals.computeIfAbsent(rule, r -> new HashMap<>()).computeIfAbsent(hold.agentId(), a -> new Day());
	}

	/** One agent's spending under one rule in the 24 hours before a moment. Moments must not go backwards. */
	private static class Day {

		final Deque<Past> holds = new ArrayDeque<>();

		long total(OffsetDateTime at) {
			while (!holds.isEmpty() && !holds.peekFirst().createdAt().isAfter(at.minusHours(24))) {
				holds.removeFirst();
			}
			return holds.stream().mapToLong(Past::amount).sum();
		}

	}

}
