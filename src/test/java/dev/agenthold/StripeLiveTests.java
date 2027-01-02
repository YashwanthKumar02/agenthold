package dev.agenthold;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import dev.agenthold.Connector.Kind;
import dev.agenthold.Connector.Transaction;
import dev.agenthold.Hold.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** Checks our idea of Stripe against the real one, in test mode. Runs only when STRIPE_API_KEY is a test key. */
@EnabledIfEnvironmentVariable(named = "STRIPE_API_KEY", matches = "(sk|rk)_test_.+")
class StripeLiveTests {

	static final String URL = "https://api.stripe.com";

	final String key = System.getenv("STRIPE_API_KEY");

	final StripeConnector stripe = new StripeConnector(RestClient.builder(), URL, key, "acme");

	@Test
	void repeatingARefundReturnsTheFirstOne() {
		String payment = pay(900);
		Caller bot = new Caller("acme", "bot", false);
		var request = new HoldRequest(UUID.randomUUID(), null, "refund", payment, 400, null);
		stripe.check(bot, request, "USD");
		assertThatThrownBy(() -> stripe.check(bot, request, "INR")).hasMessageContaining("USD");

		Instant start = Instant.now().minusSeconds(60);
		Hold hold = hold(payment, 400);
		assertThat(stripe.transactions(hold)).isEmpty();
		assertThat(stripe.send(hold, Kind.EXECUTE)).isTrue();
		assertThat(stripe.send(hold, Kind.EXECUTE)).isTrue();

		var once = new Transaction(hold.id(), Kind.EXECUTE, 400, false);
		assertThat(stripe.transactions(hold)).containsExactly(once);
		assertThat(stripe.transactionsSince(start)).containsOnlyOnce(once);
		assertThat(stripe.send(hold(payment, 501), Kind.EXECUTE)).as("more than is left").isFalse();
	}

	private static Hold hold(String payment, long amount) {
		var now = OffsetDateTime.now();
		return new Hold(UUID.randomUUID(), "acme", UUID.randomUUID(), null, "bot", "refund", payment, amount,
				null, Status.CAPTURE_UNKNOWN, false, null, null, now, now, now);
	}

	private String pay(long amount) {
		return (String) RestClient.create(URL)
			.post()
			.uri("/v1/payment_intents")
			.headers(headers -> headers.setBearerAuth(key))
			.contentType(MediaType.APPLICATION_FORM_URLENCODED)
			.body("amount=%d&currency=usd&confirm=true&payment_method=pm_card_visa&payment_method_types[]=card"
				.formatted(amount))
			.retrieve()
			.body(Map.class)
			.get("id");
	}

}
