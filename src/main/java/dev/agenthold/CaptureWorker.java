package dev.agenthold;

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
		holds.start(id).ifPresent(hold -> {
			Kind kind = hold.status() == Status.CAPTURE_UNKNOWN ? Kind.EXECUTE : Kind.REVERSE;
			// No clear answer: leave it UNKNOWN for the Reconciler. Trying again could pay twice.
			provider.send(hold, kind).ifPresent(done -> holds.finish(id, done));
		});
	}

}
