package dev.agenthold;

import java.util.Optional;
import java.util.UUID;

import dev.agenthold.Hold.Status;
import dev.agenthold.ProviderClient.Kind;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Calls the provider outside any transaction, so a slow provider never holds database locks. */
@Component
class CaptureWorker {

	enum Queue {
		POSTGRES, KAFKA
	}

	private final HoldService holds;

	private final ProviderClient provider;

	/** Taking the queue as an enum stops the app at startup if its name is wrong. Otherwise nothing would run. */
	CaptureWorker(HoldService holds, ProviderClient provider, @Value("${agenthold.queue}") Queue queue) {
		this.holds = holds;
		this.provider = provider;
	}

	void work(UUID id) {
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
