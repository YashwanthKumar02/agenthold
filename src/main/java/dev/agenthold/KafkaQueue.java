package dev.agenthold;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Moves outbox rows to Kafka, which shares them between instances. A crash after sending but before the delete commits sends a message twice,
 * which is safe because HoldService.start only starts a hold once.
 */
@Component
@ConditionalOnProperty(name = "agenthold.queue", havingValue = "kafka")
class KafkaQueue {

	private static final String TOPIC = "hold-work";

	private record Row(long id, UUID holdId, String traceparent) {
	}

	private final JdbcClient jdbc;

	private final KafkaTemplate<String, String> kafka;

	private final CaptureWorker worker;

	KafkaQueue(JdbcClient jdbc, KafkaTemplate<String, String> kafka, CaptureWorker worker) {
		this.jdbc = jdbc;
		this.kafka = kafka;
		this.worker = worker;
	}

	@Bean
	static NewTopic holdWorkTopic() {
		return new NewTopic(TOPIC, 3, (short) 1);
	}

	@Scheduled(fixedDelay = 500)
	@Transactional
	void publish() throws Exception {
		List<Row> rows = jdbc.sql("""
				select o.* from outbox o join hold h on h.id = o.hold_id
				where h.run_at is null or h.run_at <= now()
				order by o.id limit 100 for update of o skip locked""")
			.query(Row.class)
			.list();
		var sends = rows.stream()
			.map(row -> kafka.send(message(row)))
			.toList();
		for (var send : sends) {
			send.get(10, TimeUnit.SECONDS);
		}
		if (!rows.isEmpty()) {
			jdbc.sql("delete from outbox where id in (:ids)")
				.param("ids", rows.stream().map(Row::id).toList())
				.update();
		}
	}

	@KafkaListener(topics = TOPIC)
	void receive(String holdId) {
		worker.work(UUID.fromString(holdId));
	}

	/** The worker continues the trace of the request that queued this hold. */
	private static ProducerRecord<String, String> message(Row row) {
		var message = new ProducerRecord<>(TOPIC, row.holdId().toString(), row.holdId().toString());
		if (row.traceparent() != null) {
			message.headers().add("traceparent", row.traceparent().getBytes(StandardCharsets.UTF_8));
		}
		return message;
	}

}
