package dev.agenthold;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Works through the outbox without Kafka. Rows are deleted before the work starts, so no lock is held while a
 * provider is slow. If we crash in between, the hold is still PENDING and Reconciler.requeueStuck queues it again.
 */
@Component
@ConditionalOnProperty(name = "agenthold.queue", havingValue = "postgres")
class PostgresQueue {

	private static final Logger log = LoggerFactory.getLogger(PostgresQueue.class);

	private record Row(UUID holdId, String traceparent) {
	}

	private final JdbcClient jdbc;

	private final CaptureWorker worker;

	private final Tracer tracer;

	private final Propagator propagator;

	PostgresQueue(JdbcClient jdbc, CaptureWorker worker, Tracer tracer, Propagator propagator) {
		this.jdbc = jdbc;
		this.worker = worker;
		this.tracer = tracer;
		this.propagator = propagator;
	}

	// shortcut: a slow call delays the next batch by up to 10 seconds, use Kafka when that is too slow
	@Scheduled(fixedDelay = 500)
	void runBatch() {
		List<Row> rows = jdbc.sql("""
				delete from outbox where id in (
				    select o.id from outbox o join hold h on h.id = o.hold_id
				    where h.run_at is null or h.run_at <= now()
				    order by o.id limit 50 for update of o skip locked)
				returning hold_id, traceparent""").query(Row.class).list();
		// Closing the executor waits for the whole batch.
		try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
			rows.forEach(row -> threads.execute(() -> run(row)));
		}
	}

	/** Continues the trace of the request that queued this hold. */
	private void run(Row row) {
		Map<String, String> context = row.traceparent() == null ? Map.of() : Map.of("traceparent", row.traceparent());
		Span span = propagator.extract(context, Map::get).name("hold-work").start();
		try (var scope = tracer.withSpan(span)) {
			worker.work(row.holdId());
		}
		catch (RuntimeException e) {
			span.error(e);
			log.error("Hold {} was not worked on and will be queued again", row.holdId(), e);
		}
		finally {
			span.end();
		}
	}

}
