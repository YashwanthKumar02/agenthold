package dev.agenthold;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

public record Hold(UUID id, String tenantId, UUID budgetId, String taskId, String agentId, String action,
		String target, long amount, Status status, boolean undoRequested, String decidedBy, OffsetDateTime decidedAt,
		OffsetDateTime createdAt, OffsetDateTime expiresAt, OffsetDateTime runAt) {

	/** Each status says which account the hold's money sits in while the hold is in it. */
	public enum Status {

		AWAITING_APPROVAL("HELD"), DENIED("AVAILABLE"),

		AUTHORIZED("HELD"), VOIDED("AVAILABLE"), EXPIRED("AVAILABLE"),

		/** PENDING: the provider has not been called. UNKNOWN: it may have been, and we have no answer yet. */
		CAPTURE_PENDING("HELD"), CAPTURE_UNKNOWN("HELD"), CAPTURED("SPENT"), FAILED("AVAILABLE"),

		REVERSAL_PENDING("SPENT"), REVERSAL_UNKNOWN("SPENT"), REVERSED("AVAILABLE"), REVERSAL_FAILED("SPENT");

		/** The money is back in the budget. */
		static final Set<Status> RELEASED = Arrays.stream(values())
			.filter(status -> status.account.equals("AVAILABLE"))
			.collect(Collectors.toUnmodifiableSet());

		final String account;

		Status(String account) {
			this.account = account;
		}

	}

	HoldRequest request() {
		return new HoldRequest(budgetId, taskId, action, target, amount);
	}

}
