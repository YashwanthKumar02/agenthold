package dev.agenthold;

import java.time.OffsetDateTime;
import java.util.UUID;

public record Hold(UUID id, UUID budgetId, String agentId, String action, String target, long amount,
		Status status, OffsetDateTime expiresAt) {

	public enum Status {
		AUTHORIZED, CAPTURED, VOIDED, EXPIRED
	}

}
