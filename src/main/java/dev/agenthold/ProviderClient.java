package dev.agenthold;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import dev.agenthold.Connector.Kind;
import dev.agenthold.Connector.Transaction;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

/** Calls the connector, and stops calling it for a while when the provider looks down. */
@Component
class ProviderClient {

	private final Connector connector;

	/** Opens for a minute once half of the last 100 calls gave no clear answer. */
	private final CircuitBreaker breaker = CircuitBreaker.ofDefaults("provider");

	ProviderClient(Connector connector) {
		this.connector = connector;
	}

	/** False while the provider looks down. After true, call either send or skip. */
	boolean ready() {
		return breaker.tryAcquirePermission();
	}

	void skip() {
		breaker.releasePermission();
	}

	/** True if done, false if refused, empty if we cannot tell. Never retried here. */
	Optional<Boolean> send(Hold hold, Kind kind) {
		long start = System.nanoTime();
		try {
			boolean done = connector.send(hold, kind);
			breaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
			return Optional.of(done);
		}
		catch (RestClientException unclear) {
			breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, unclear);
			return Optional.empty();
		}
	}

	boolean safeToRepeat() {
		return connector.safeToRepeat();
	}

	/** What the provider's own records say: done, failed, or empty if they have nothing. */
	Optional<Boolean> lookUp(Hold hold, Kind kind) {
		return result(connector.transactions(hold), kind);
	}

	List<Transaction> transactionsSince(Instant start) {
		return connector.transactionsSince(start);
	}

	static Optional<Boolean> result(List<Transaction> found, Kind kind) {
		var ofKind = found.stream().filter(t -> t.kind() == kind).toList();
		return ofKind.isEmpty() ? Optional.empty() : Optional.of(ofKind.stream().anyMatch(t -> !t.failed()));
	}

}
