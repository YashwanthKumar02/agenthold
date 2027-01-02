package dev.agenthold;

import java.util.List;
import java.util.Optional;
import java.util.function.ToLongFunction;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * Lets an agent spend from a budget. Null means any agent, any action or no limit. At least one rule must match a
 * request, and it must respect the limits of every rule that matches.
 */
public record Rule(@Size(max = 200) @Pattern(regexp = ".*\\S.*") String agent,
		@Size(max = 200) @Pattern(regexp = ".*\\S.*") String action, @Positive Long maxAmount,
		@Positive Long dailyLimit) {

	public enum Reason {
		NO_RULE, OVER_MAX_AMOUNT, OVER_DAILY_LIMIT
	}

	public record Refusal(Reason reason, Long limit) {

		String message() {
			return switch (reason) {
				case NO_RULE -> "No rule lets you do this with this budget";
				case OVER_MAX_AMOUNT -> "You can spend at most " + limit + " at once from this budget";
				case OVER_DAILY_LIMIT -> "You can spend at most " + limit + " in 24 hours from this budget";
			};
		}

	}

	/** For the history, where people read it. */
	String text(String currency) {
		return "%s: %s, %s at once, %s in 24 hours".formatted(agent == null ? "any agent" : agent,
				action == null ? "any action" : action,
				maxAmount == null ? "no limit" : "at most " + Money.text(maxAmount, currency),
				dailyLimit == null ? "no limit" : "at most " + Money.text(dailyLimit, currency));
	}

	boolean matches(String agentId, String requested) {
		return (agent == null || agent.equals(agentId)) && (action == null || action.equals(requested));
	}

	/** Both the real check and the trial use this. The daily total covers what the rule matches, this request too. */
	static Optional<Refusal> refusal(List<Rule> rules, String agentId, String action, long amount,
			ToLongFunction<Rule> dailyTotal) {
		var matching = rules.stream().filter(rule -> rule.matches(agentId, action)).toList();
		if (matching.isEmpty()) {
			return Optional.of(new Refusal(Reason.NO_RULE, null));
		}
		for (Rule rule : matching) {
			if (rule.maxAmount != null && amount > rule.maxAmount) {
				return Optional.of(new Refusal(Reason.OVER_MAX_AMOUNT, rule.maxAmount));
			}
			if (rule.dailyLimit != null && dailyTotal.applyAsLong(rule) > rule.dailyLimit) {
				return Optional.of(new Refusal(Reason.OVER_DAILY_LIMIT, rule.dailyLimit));
			}
		}
		return Optional.empty();
	}

}
