package dev.agenthold;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stripe calls this when a refund changes. The message is only a hint to ask Stripe now, so late, repeated or
 * reordered messages do no harm, and a lost one only means waiting for the Reconciler.
 */
@RestController
@ConditionalOnProperty(name = "agenthold.provider", havingValue = "stripe")
class StripeWebhook {

	private static final int MAX_BYTES = 256 * 1024;

	private static final long MAX_AGE_SECONDS = 300;

	private record Event(String type, Data data) {
	}

	private record Data(Refund object) {
	}

	private record Refund(Map<String, String> metadata) {
	}

	private final Reconciler reconciler;

	private final JsonMapper json;

	private final String secret;

	StripeWebhook(Reconciler reconciler, JsonMapper json, @Value("${stripe.webhook-secret}") String secret) {
		this.reconciler = reconciler;
		this.json = json;
		this.secret = secret;
	}

	@PostMapping("/webhooks/stripe")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void receive(HttpServletRequest request,
			@RequestHeader(name = "Stripe-Signature", defaultValue = "") String signature) throws IOException {
		byte[] body = request.getInputStream().readNBytes(MAX_BYTES + 1);
		if (body.length > MAX_BYTES || !signed(body, signature, secret, Instant.now())) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Not signed by Stripe");
		}
		String text = new String(body, StandardCharsets.UTF_8);
		// Other events have other shapes, so look at the type before reading the rest.
		if (!json.readTree(text).path("type").asString("").startsWith("refund.")) {
			return;
		}
		Map<String, String> metadata = json.readValue(text, Event.class).data().object().metadata();
		String hold = metadata == null ? null : metadata.get(StripeConnector.HOLD);
		if (hold != null && hold.matches("[0-9a-f-]{36}")) {
			reconciler.settle(UUID.fromString(hold));
		}
	}

	static boolean signed(byte[] body, String header, String secret, Instant now) {
		if (secret.isBlank()) {
			return false;
		}
		String[] parts = header.split(",");
		String time = Arrays.stream(parts).filter(p -> p.startsWith("t=")).map(p -> p.substring(2)).findFirst().orElse("");
		if (!time.matches("\\d{1,12}") || Math.abs(now.getEpochSecond() - Long.parseLong(time)) > MAX_AGE_SECONDS) {
			return false;
		}
		byte[] expected = signature(body, time, secret).getBytes(StandardCharsets.UTF_8);
		return Arrays.stream(parts)
			.filter(part -> part.startsWith("v1="))
			.anyMatch(part -> MessageDigest.isEqual(expected, part.substring(3).getBytes(StandardCharsets.UTF_8)));
	}

	static String signature(byte[] body, String time, String secret) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			mac.update((time + ".").getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(mac.doFinal(body));
		}
		catch (GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}

}
