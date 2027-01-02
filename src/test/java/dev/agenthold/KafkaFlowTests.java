package dev.agenthold;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/** Every test in CaptureFlowTests, with Kafka carrying the work. */
@Import(KafkaFlowTests.Kafka.class)
@SpringBootTest(properties = "agenthold.queue=kafka")
class KafkaFlowTests extends CaptureFlowTests {

	@TestConfiguration(proxyBeanMethods = false)
	static class Kafka {

		@Bean
		@ServiceConnection
		KafkaContainer kafkaContainer() {
			return new KafkaContainer(DockerImageName.parse("apache/kafka:4.1.1"));
		}

	}

}
