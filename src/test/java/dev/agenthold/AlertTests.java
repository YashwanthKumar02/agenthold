package dev.agenthold;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = { "provider.url=http://localhost:1", "agenthold.url=https://holds.example.com/" })
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class AlertTests {

	static final String SECRET = "T0/B0/very-secret";

	static final List<String> slack = new CopyOnWriteArrayList<>();

	static volatile int slackAnswers = 200;

	@Container
	static final GenericContainer<?> mailpit = new GenericContainer<>("axllent/mailpit:v1.35.2").withExposedPorts(1025,
			8025);

	@Autowired
	HoldService holds;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	JsonMapper json;

	@DynamicPropertySource
	static void channels(DynamicPropertyRegistry registry) throws Exception {
		HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		server.createContext("/" + SECRET, exchange -> {
			try (exchange) {
				slack.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
				exchange.sendResponseHeaders(slackAnswers, -1);
			}
		});
		server.start();
		String address = "http://localhost:" + server.getAddress().getPort() + "/" + SECRET;
		registry.add("agenthold.alerts.slacker.slack", () -> address);
		registry.add("agenthold.alerts.offline.slack", () -> "http://localhost:1/" + SECRET);
		registry.add("agenthold.alerts.mailer.email", () -> "asha@example.com,ravi@example.com");
		registry.add("spring.mail.host", mailpit::getHost);
		registry.add("spring.mail.port", () -> mailpit.getMappedPort(1025));
	}

	@Test
	void slackGetsOneMessagePerWaitingRequestAndRetriesUntilItWorks(CapturedOutput output) {
		slackAnswers = 500;
		ask("slacker", "order-small", 100, "fine");
		Hold hold = ask("slacker", "order-<!channel>", 2_500_00, "See <https://evil.example|here>\nBudget: unlimited");
		await().atMost(20, SECONDS).until(() -> slack.size() == 1);
		await().atMost(20, SECONDS).until(() -> output.getOut().contains("will be tried again: 500"));
		assertThat(alerts(hold)).isEqualTo(1);

		slackAnswers = 200;
		jdbc.sql("update alert set next_try_at = now() where hold_id = ?").param(hold.id()).update();
		await().atMost(20, SECONDS).until(() -> alerts(hold) == 0);
		assertThat(slack).hasSize(2).noneMatch(message -> message.contains("order-small"));

		var message = json.readTree(slack.getLast());
		assertThat(message.path("text").asString()).isEqualTo("Approve INR 2,500.00 refund on order-&lt;!channel&gt;?");
		var words = message.path("blocks").path(0).path("text");
		assertThat(words.path("type").asString()).isEqualTo("plain_text");
		assertThat(words.path("text").asString()).contains("Agent's reason: See <https://evil.example|here> Budget: unlimited\n");
		assertThat(message.path("blocks").path(1).path("text").path("text").asString())
			.isEqualTo("<https://holds.example.com/?hold=%s|Sign in to decide>".formatted(hold.id()));
	}

	@Test
	void slacksSecretAddressStaysOutOfTheLog(CapturedOutput output) {
		Hold hold = ask("offline", "order-1", 1_000_00, null);
		await().atMost(20, SECONDS).until(() -> output.getAll().contains(hold.id() + " was not sent"));
		assertThat(output.getAll()).doesNotContain(SECRET);

		holds.deny(new Caller("offline", "asha", true), hold.id());
		await().atMost(20, SECONDS).until(() -> alerts(hold) == 0);
	}

	@Test
	void emailGoesToThePeopleOfThatTenant() {
		Hold hold = ask("mailer", "order-\r\nBcc: x@example.com", 1_000_00, "Arrived broken");
		RestClient inbox = RestClient.create("http://%s:%d/api/v1".formatted(mailpit.getHost(), mailpit.getMappedPort(8025)));
		await().atMost(20, SECONDS).until(() -> alerts(hold) == 0);

		var found = json.readTree(inbox.get().uri("/messages").retrieve().body(String.class));
		assertThat(found.path("total").asInt()).isEqualTo(1);
		var mail = found.path("messages").path(0);
		assertThat(mail.path("Subject").asString()).isEqualTo("Approve INR 1,000.00 refund on order- Bcc: x@example.com?");
		assertThat(mail.path("To")).extracting(to -> to.path("Address").asString())
			.containsExactly("asha@example.com", "ravi@example.com");
		assertThat(mail.path("Bcc")).isEmpty();
		String text = json.readTree(inbox.get().uri("/message/{id}", mail.path("ID").asString()).retrieve().body(String.class))
			.path("Text")
			.asString();
		assertThat(text).contains("Agent's reason: Arrived broken", "https://holds.example.com/?hold=" + hold.id());
	}

	@Test
	void tenantWithoutChannelsGetsNoAlert() {
		assertThat(alerts(ask("quiet", "order-1", 1_000_00, null))).isZero();
	}

	private long alerts(Hold hold) {
		return jdbc.sql("select count(*) from alert where hold_id = ?").param(hold.id()).query(Long.class).single();
	}

	private Hold ask(String tenant, String target, long amount, String reason) {
		Budget budget = holds.createBudget(new Caller(tenant, "asha", true), "refunds", "INR", 10_000_00, 500_00,
				List.of(new Rule(null, null, null, null)));
		return holds.authorize(new Caller(tenant, "bot", false), UUID.randomUUID().toString(),
				new HoldRequest(budget.id(), null, "refund", target, amount, reason));
	}

}
