package dev.agenthold;

import java.util.Optional;
import java.util.UUID;

import dev.agenthold.Hold.Status;
import dev.agenthold.ProviderClient.Kind;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/** Calls the provider outside any transaction, so a slow provider never holds database locks. */
@Component
class CaptureWorker {

	private final HoldService holds;

	private final ProviderClient provider;

	CaptureWorker(HoldService holds, ProviderClient provider) {
		this.holds = holds;
		this.provider = provider;
	}

	@KafkaListener(topics = OutboxRelay.TOPIC)
	void work(String holdId) {
		UUID id = UUID.fromString(holdId);
		if (!provider.ready()) {
			// Leave it PENDING, not UNKNOWN: we know it did not run. Reconciler.requeueStuck queues it again.
			return;
		}
		Optional<Hold> started;
		try {
			started = holds.start(id);
		}
		catch (RuntimeException e) {
			provider.skip();
			throw e;
		}
		if (started.isEmpty()) {
			provider.skip();
			return;
		}
		started.ifPresent(hold -> {
			Kind kind = hold.status() == Status.CAPTURE_UNKNOWN ? Kind.EXECUTE : Kind.REVERSE;
			// No clear answer: leave it UNKNOWN for the Reconciler. Trying again could pay twice.
			provider.send(hold, kind).ifPresent(done -> holds.finish(id, done));
		});
	}

}
