package dev.agenthold;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

/** Refunds payments on Stripe. A hold's action is "refund" and its target is the PaymentIntent's id. */
@Component
@ConditionalOnProperty(name = "agenthold.provider", havingValue = "stripe")
class StripeConnector implements Connector {

	static final String HOLD = "agenthold_hold";

	/** These say that the request was wrong, so nothing happened and trying again will not help. */
	private static final Set<Integer> REFUSED = Set.of(400, 402, 404);

	private record Intent(String currency, @JsonProperty("amount_received") long received) {
	}

	private record Details(String currency, @JsonProperty("amount_received") long received, long created,
			String description, @JsonProperty("latest_charge") Charge charge) {
	}

	private record Charge(@JsonProperty("amount_refunded") long refunded) {
	}

	private record Refund(String id, long amount, String status, Map<String, String> metadata) {

		boolean failed() {
			return "failed".equals(status) || "canceled".equals(status);
		}

	}

	private record Page(List<Refund> data, @JsonProperty("has_more") boolean hasMore) {
	}

	private final RestClient http;

	private final String tenant;

	StripeConnector(RestClient.Builder builder, @Value("${stripe.url}") String url,
			@Value("${stripe.api-key}") String key, @Value("${stripe.tenant}") String tenant) {
		if (!key.matches("(sk|rk)_test_\\S+")) {
			throw new IllegalArgumentException(
					"stripe.api-key must be a Stripe test key. AgentHold does not move live money yet.");
		}
		if (tenant.isBlank()) {
			throw new IllegalArgumentException("stripe.tenant must name the tenant that owns this Stripe account");
		}
		this.tenant = tenant;
		this.http = builder.baseUrl(url)
			.requestFactory(HttpConnector.requests(Duration.ofSeconds(8)))
			.defaultHeaders(headers -> {
				headers.setBearerAuth(key);
				headers.set("Stripe-Version", "2025-03-31.basil");
			})
			.build();
	}

	@Override
	public void check(Caller caller, HoldRequest request, String currency) {
		if (!tenant.equals(caller.tenantId())) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Your tenant has no Stripe account here");
		}
		if (!request.action().equals("refund")) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The only action for Stripe is refund");
		}
		// The id goes into a URL, so it must not be able to change which URL that is.
		if (!request.target().matches("pi_[A-Za-z0-9_]+")) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The target must be a payment id like pi_123");
		}
		Intent payment;
		try {
			payment = http.get().uri("/v1/payment_intents/{id}", request.target()).retrieve().body(Intent.class);
		}
		catch (HttpClientErrorException.NotFound e) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Stripe has no payment " + request.target());
		}
		catch (RestClientException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Could not check the payment with Stripe",
					e);
		}
		if (!payment.currency().equalsIgnoreCase(currency)) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The payment is in %s but the budget is in %s"
				.formatted(payment.currency().toUpperCase(), currency));
		}
		if (request.amount() > payment.received()) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The refund is larger than the payment");
		}
	}

	@Override
	public Optional<Payment> payment(Hold hold) {
		Details found = http.get()
			.uri("/v1/payment_intents/{id}?expand[]=latest_charge", hold.target())
			.retrieve()
			.body(Details.class);
		return Optional.of(new Payment(found.received(), found.charge() == null ? 0 : found.charge().refunded(),
				found.currency().toUpperCase(), Instant.ofEpochSecond(found.created()).atOffset(ZoneOffset.UTC),
				found.description()));
	}

	@Override
	public boolean send(Hold hold, Kind kind) {
		if (kind == Kind.REVERSE) {
			return false;
		}
		var form = new LinkedMultiValueMap<String, String>();
		form.add("payment_intent", hold.target());
		form.add("amount", Long.toString(hold.amount()));
		form.add("metadata[" + HOLD + "]", hold.id().toString());
		try {
			Refund refund = http.post()
				.uri("/v1/refunds")
				.header("Idempotency-Key", hold.id().toString())
				.contentType(MediaType.APPLICATION_FORM_URLENCODED)
				.body(form)
				.retrieve()
				.body(Refund.class);
			return !refund.failed();
		}
		catch (HttpClientErrorException e) {
			if (REFUSED.contains(e.getStatusCode().value())) {
				return false;
			}
			throw e; // A bad key or too many requests: it did not run, and can once that is fixed.
		}
	}

	/** Stripe's API cannot take a card refund back. */
	@Override
	public boolean reversible() {
		return false;
	}

	/** Stripe keeps an Idempotency-Key for at least a day. */
	@Override
	public boolean safeToRepeat() {
		return true;
	}

	/** Uses the list and not Stripe's search, which can be a minute or more behind. */
	@Override
	public List<Transaction> transactions(Hold hold) {
		return refunds("payment_intent", hold.target()).stream()
			.filter(refund -> refund.reference().equals(hold.id()))
			.toList();
	}

	@Override
	public List<Transaction> transactionsSince(Instant start) {
		return refunds("created[gte]", Long.toString(start.getEpochSecond()));
	}

	/** Only refunds made by AgentHold. */
	private List<Transaction> refunds(String filter, String value) {
		List<Transaction> found = new ArrayList<>();
		String last = null;
		Page page;
		do {
			var uri = UriComponentsBuilder.fromPath("/v1/refunds").queryParam("limit", 100).queryParam(filter, "{value}");
			if (last != null) {
				uri.queryParam("starting_after", last);
			}
			page = http.get().uri(uri.build().toUriString(), value).retrieve().body(Page.class);
			for (Refund refund : page.data()) {
				last = refund.id();
				String hold = refund.metadata() == null ? null : refund.metadata().get(HOLD);
				// People can edit metadata in Stripe, so it may not be an id.
				if (hold != null && hold.matches("[0-9a-f-]{36}")) {
					found.add(new Transaction(UUID.fromString(hold), Kind.EXECUTE, refund.amount(), refund.failed()));
				}
			}
		}
		while (page.hasMore() && !page.data().isEmpty());
		return found;
	}

}
