package dev.agenthold;

import java.net.URI;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * Tells people that a request waits for them. An alert only links to the page: deciding needs signing in. It is sent
 * until it works or somebody decides, and a crash at the wrong moment can send it twice.
 */
@Component
class Alerts {

	private static final Logger log = LoggerFactory.getLogger(Alerts.class);

	enum Channel {
		SLACK, EMAIL
	}

	private record Waiting(long id, Channel channel, UUID holdId, String tenantId, String agentId, String action,
			String target, long amount, String reason, OffsetDateTime expiresAt, String budget, String currency) {
	}

	private final JdbcClient jdbc;

	private final AlertSettings settings;

	private final JavaMailSender mail;

	/** Not Spring's shared builder: that one records each address, and Slack's is a secret, in the traces. */
	private final RestClient http = RestClient.builder()
		.requestFactory(HttpConnector.requests(Duration.ofSeconds(8)))
		.build();

	private final AtomicLong late;

	Alerts(JdbcClient jdbc, AlertSettings settings, ObjectProvider<JavaMailSender> mail, MeterRegistry metrics) {
		this.jdbc = jdbc;
		this.settings = settings;
		this.mail = mail.getIfAvailable();
		this.late = metrics.gauge("agenthold.alerts.late", new AtomicLong());
		if (this.mail == null && settings.alerts().values().stream().anyMatch(c -> !c.email().isEmpty())) {
			throw new IllegalArgumentException("Email alerts need spring.mail.host");
		}
	}

	/** Call in the transaction that stores the hold. */
	void queue(Hold hold) {
		var channels = settings.alerts().get(hold.tenantId());
		if (channels == null) {
			return;
		}
		if (channels.slack() != null) {
			queue(hold, Channel.SLACK);
		}
		if (!channels.email().isEmpty()) {
			queue(hold, Channel.EMAIL);
		}
	}

	private void queue(Hold hold, Channel channel) {
		jdbc.sql("insert into alert (hold_id, channel) values (?, ?)").params(hold.id(), channel.name()).update();
	}

	/** Does not wait for the sending, because every scheduled job shares one thread. */
	@Scheduled(fixedDelay = 2_000)
	void send() {
		jdbc.sql("""
				delete from alert a using hold h
				where h.id = a.hold_id and (h.status <> 'AWAITING_APPROVAL' or h.expires_at <= now())""").update();
		// Claimed by moving the next try, at least 30 seconds on. That is longer than one try can take.
		List<Waiting> due = jdbc.sql("""
				with due as (
				    update alert set attempts = attempts + 1,
				                     next_try_at = now() + least(30 * 2 ^ least(attempts, 10), 3600) * interval '1 second'
				    where id in (select id from alert where next_try_at <= now() order by id limit 20
				                 for update skip locked)
				    returning *)
				select d.id, d.channel, h.id as hold_id, h.tenant_id, h.agent_id, h.action, h.target, h.amount, h.reason,
				       h.expires_at, b.name as budget, b.currency
				from due d join hold h on h.id = d.hold_id join budget b on b.id = h.budget_id""")
			.query(Waiting.class)
			.list();
		due.forEach(alert -> Thread.startVirtualThread(() -> send(alert)));
		late.set(jdbc.sql("select count(*) from alert where attempts > 1").query(Long.class).single());
	}

	private void send(Waiting alert) {
		try {
			var channels = settings.alerts().get(alert.tenantId());
			// Without a channel, someone turned it off after this was queued.
			if (alert.channel() == Channel.SLACK && channels != null && channels.slack() != null) {
				slack(channels.slack(), alert);
			}
			if (alert.channel() == Channel.EMAIL && channels != null && !channels.email().isEmpty()) {
				email(channels.email(), alert);
			}
			jdbc.sql("delete from alert where id = ?").param(alert.id()).update();
		}
		catch (RuntimeException e) {
			// Not the message or the stack trace: they can contain Slack's secret address.
			String why = e instanceof RestClientResponseException answer
					? answer.getStatusCode().value() + " " + oneLine(answer.getResponseBodyAsString())
					: e.getClass().getSimpleName();
			log.warn("The {} alert for hold {} was not sent and will be tried again: {}", alert.channel(),
					alert.holdId(), why);
		}
	}

	private void slack(URI address, Waiting alert) {
		// Plain text shows agents' words as written, so they cannot mention people or hide a link.
		http.post()
			.uri(address)
			.contentType(MediaType.APPLICATION_JSON)
			.body(Map.of("text", escape(title(alert)), "blocks",
					List.of(section("plain_text", title(alert) + "\n" + details(alert)),
							section("mrkdwn", "<%s|Sign in to decide>".formatted(link(alert))))))
			.retrieve()
			.toBodilessEntity();
	}

	private static Map<String, Object> section(String type, String text) {
		return Map.of("type", "section", "text", Map.of("type", type, "text", text));
	}

	private void email(List<String> to, Waiting alert) {
		var message = new SimpleMailMessage();
		message.setFrom(settings.alertsFrom());
		message.setTo(to.toArray(String[]::new));
		message.setSubject(title(alert));
		message.setText("%s%n%n%s%n%nSign in to decide: %s%n".formatted(title(alert), details(alert), link(alert)));
		mail.send(message);
	}

	private static String title(Waiting alert) {
		return oneLine("Approve %s %s on %s?".formatted(Money.text(alert.amount(), alert.currency()), alert.action(),
				alert.target()));
	}

	private static String details(Waiting alert) {
		String expires = DateTimeFormatter.ofPattern("d MMM, HH:mm 'UTC'", Locale.ENGLISH)
			.format(alert.expiresAt().atZoneSameInstant(ZoneOffset.UTC));
		return """
				Agent: %s
				Budget: %s
				Agent's reason: %s
				Expires: %s""".formatted(oneLine(alert.agentId()), oneLine(alert.budget()),
				alert.reason() == null ? "none given" : oneLine(alert.reason()), expires);
	}

	private String link(Waiting alert) {
		return settings.url().toString().replaceAll("/+$", "") + "/?hold=" + alert.holdId();
	}

	/** So that an agent's text cannot add lines that look like ours. */
	private static String oneLine(String text) {
		return text.replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}]+", " ");
	}

	private static String escape(String text) {
		return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
	}

}
