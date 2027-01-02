package dev.agenthold;

import java.util.UUID;

/** Holds above approvalAbove wait for a person. */
public record Budget(UUID id, String name, String currency, long approvalAbove, long available, long held,
		long spent, boolean closed) {
}
