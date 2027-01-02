package dev.agenthold;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * How AgentHold talks to one provider. Implement this to add another one. Every transaction must carry the hold's
 * id, because that is how an unknown result is settled later.
 */
interface Connector {

	enum Kind {
		EXECUTE, REVERSE
	}

	/** What the provider has on record. Failed means it was accepted once, but did not happen in the end. */
	record Transaction(UUID reference, Kind kind, long amount, boolean failed) {
	}

	/** The payment that a hold is about. Refunded includes refunds made outside AgentHold. */
	record Payment(long amount, long refunded, String currency, OffsetDateTime createdAt, String description) {
	}

	/** Throws a ResponseStatusException if the provider could never carry this out. Nothing is reserved yet. */
	default void check(Caller caller, HoldRequest request, String currency) {
	}

	/** Shown to the person who decides. Throws a RestClientException if the provider does not answer. */
	default Optional<Payment> payment(Hold hold) {
		return Optional.empty();
	}

	/** True if done, false if refused. Throws a RestClientException if the result is not certain. */
	boolean send(Hold hold, Kind kind);

	/** True if sending the same hold again within a day can never do it twice. */
	default boolean safeToRepeat() {
		return false;
	}

	/** False if a finished action cannot be taken back. It then waits for the undo window before it runs. */
	default boolean reversible() {
		return true;
	}

	List<Transaction> transactions(Hold hold);

	List<Transaction> transactionsSince(Instant start);

}
