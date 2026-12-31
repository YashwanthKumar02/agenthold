package dev.agenthold;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Moves outbox rows to Kafka. A crash after sending but before the delete commits sends a message twice,
 * which is safe because HoldService.start only starts a hold once.
 */
@Component
class OutboxRelay {

	static final String TOPIC = "hold-work";

	private record Row(long id, UUID holdId) {
	}

	private final JdbcClient jdbc;

	private final KafkaTemplate<String, String> kafka;

	OutboxRelay(JdbcClient jdbc, KafkaTemplate<String, String> kafka) {
		this.jdbc = jdbc;
		this.kafka = kafka;
	}

	@Bean
	static NewTopic holdWorkTopic() {
		return new NewTopic(TOPIC, 3, (short) 1);
	}

	@Scheduled(fixedDelay = 500)
	@Transactional
	void publish() throws Exception {
		List<Row> rows = jdbc.sql("select * from outbox order by id limit 100 for update skip locked")
			.query(Row.class)
			.list();
		var sends = rows.stream()
			.map(row -> kafka.send(TOPIC, row.holdId().toString(), row.holdId().toString()))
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

}
