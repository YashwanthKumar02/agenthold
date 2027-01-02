package dev.agenthold;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** The parts of Stripe that AgentHold uses, following Stripe's documentation, with faults on request. */
class FakeStripe {

	enum Fault {

		NONE, REFUSE,
		/** Refunds, but answers too late. */
		SLOW_DONE,
		/** Answers 500 before doing anything. */
		DOWN

	}

	static class Refund {

		final String id;

		final Map<String, String> form;

		volatile String status = "succeeded";

		Refund(String id, Map<String, String> form) {
			this.id = id;
			this.form = form;
		}

		String json() {
			return """
					{"id":"%s","object":"refund","amount":%s,"currency":"inr","status":"%s","payment_intent":"%s",\
					"metadata":{"agenthold_hold":"%s"}}""".formatted(id, form.get("amount"), status,
					form.get("payment_intent"), form.get("metadata[agenthold_hold]"));
		}

	}

	final List<Refund> refunds = new CopyOnWriteArrayList<>();

	/** A reused key returns the first refund again, as Stripe does. */
	private final Map<String, Refund> byKey = new ConcurrentHashMap<>();

	/** Paging needs ids to be unique, even for refunds made at the same moment. */
	private final AtomicInteger ids = new AtomicInteger();

	/** Keys of the refunds that were lost while DOWN. */
	final Set<String> lost = ConcurrentHashMap.newKeySet();

	volatile Fault fault = Fault.NONE;

	volatile int pageSize = 100;

	final String url;

	FakeStripe() throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		server.createContext("/v1/payment_intents/pi_inr", e -> {
			// As in Stripe, the charge is only an id unless it is asked for.
			String query = e.getRequestURI().getQuery();
			boolean details = "expand[]=latest_charge".equals(query);
			String charge = details ? "{\"id\":\"ch_1\",\"amount_refunded\":250}" : "\"ch_1\"";
			reply(e, details && fault == Fault.DOWN ? 500 : 200, """
					{"currency":"inr","amount_received":900,"created":1767225600,"description":"Order 91",\
					"latest_charge":%s}""".formatted(charge));
		});
		server.createContext("/v1/payment_intents/pi_usd", e -> reply(e, 200, "{\"currency\":\"usd\",\"amount_received\":900}"));
		server.createContext("/v1/payment_intents/", e -> reply(e, 404, "{}"));
		server.createContext("/v1/refunds", this::refunds);
		server.start();
		this.url = "http://localhost:" + server.getAddress().getPort();
	}

	private void refunds(HttpExchange exchange) throws IOException {
		if (!"Bearer sk_test_fake".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
			reply(exchange, 401, "{}");
			return;
		}
		if (exchange.getRequestMethod().equals("GET")) {
			list(exchange, parse(exchange.getRequestURI().getRawQuery()));
			return;
		}
		Fault now = fault;
		if (now == Fault.DOWN) {
			lost.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
		}
		if (now == Fault.DOWN || now == Fault.REFUSE) {
			reply(exchange, now == Fault.DOWN ? 500 : 400, "{}");
			return;
		}
		Map<String, String> form = parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
		Refund refund = byKey.computeIfAbsent(exchange.getRequestHeaders().getFirst("Idempotency-Key"), key -> {
			Refund made = new Refund("re_" + ids.incrementAndGet(), form);
			refunds.add(made);
			return made;
		});
		if (now == Fault.SLOW_DONE) {
			try {
				Thread.sleep(10_000);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		reply(exchange, 200, refund.json());
	}

	private void list(HttpExchange exchange, Map<String, String> query) throws IOException {
		var matching = refunds.stream()
			.filter(r -> !query.containsKey("payment_intent") || query.get("payment_intent").equals(r.form.get("payment_intent")))
			.toList()
			.reversed();
		String after = query.get("starting_after");
		var rest = after == null ? matching
				: matching.stream().dropWhile(r -> !r.id.equals(after)).skip(1).toList();
		String data = rest.stream().limit(pageSize).map(Refund::json).collect(Collectors.joining(",", "[", "]"));
		reply(exchange, 200, "{\"object\":\"list\",\"data\":%s,\"has_more\":%s}".formatted(data, rest.size() > pageSize));
	}

	private static Map<String, String> parse(String encoded) {
		return encoded == null ? Map.of()
				: Arrays.stream(encoded.split("&"))
					.map(pair -> pair.split("=", 2))
					.collect(Collectors.toMap(pair -> URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
							pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
	}

	private static void reply(HttpExchange exchange, int status, String json) throws IOException {
		try (exchange) {
			byte[] body = json.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.sendResponseHeaders(status, body.length);
			exchange.getResponseBody().write(body);
		}
	}

}
