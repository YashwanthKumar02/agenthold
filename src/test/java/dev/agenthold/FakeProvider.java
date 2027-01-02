package dev.agenthold;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * A payment provider that misbehaves on request. It has no idempotency, so calling it twice pays twice.
 * Uses only the JDK, so it also runs on its own: java src/test/java/dev/agenthold/FakeProvider.java
 */
public class FakeProvider {

	public enum Fault {

		NONE, REFUSE,
		/** Does the work, but answers too late. */
		SLOW_DONE,
		/** Answers too late and does nothing. */
		SLOW_LOST,
		/** Does the work twice. */
		DUPLICATE,
		/** Says it worked, but does nothing. */
		LIE

	}

	record Transaction(String reference, String kind, long amount) {
	}

	final List<Transaction> transactions = new CopyOnWriteArrayList<>();

	volatile Fault fault = Fault.NONE;

	final int port;

	public FakeProvider(int port) throws IOException {
		this("localhost", port);
	}

	private FakeProvider(String host, int port) throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
		server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		server.createContext("/transactions", this::handle);
		server.createContext("/fault/", exchange -> {
			String name = exchange.getRequestURI().getPath().substring("/fault/".length());
			boolean known = Arrays.stream(Fault.values()).anyMatch(f -> f.name().equals(name));
			if (known) {
				fault = Fault.valueOf(name);
			}
			reply(exchange, known ? 200 : 404, "{}");
		});
		server.start();
		this.port = server.getAddress().getPort();
	}

	public static void main(String[] args) throws IOException {
		System.out.println("Fake provider on port " + new FakeProvider(args.length > 0 ? args[0] : "localhost", 9090).port);
	}

	private void handle(HttpExchange exchange) throws IOException {
		Map<String, String> query = query(exchange);
		if (exchange.getRequestMethod().equals("GET")) {
			reply(exchange, 200, transactions.stream()
				.filter(t -> !query.containsKey("reference") || t.reference().equals(query.get("reference")))
				.map(t -> "{\"reference\":\"%s\",\"kind\":\"%s\",\"amount\":%d}".formatted(t.reference(), t.kind(),
						t.amount()))
				.collect(Collectors.joining(",", "[", "]")));
			return;
		}
		Fault now = fault;
		int copies = switch (now) {
			case NONE, SLOW_DONE -> 1;
			case DUPLICATE -> 2;
			case REFUSE, SLOW_LOST, LIE -> 0;
		};
		for (int i = 0; i < copies; i++) {
			transactions
				.add(new Transaction(query.get("reference"), query.get("kind"), Long.parseLong(query.get("amount"))));
		}
		if (now == Fault.SLOW_DONE || now == Fault.SLOW_LOST) {
			try {
				Thread.sleep(4_000);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		reply(exchange, now == Fault.REFUSE ? 422 : 200, "{}");
	}

	private static Map<String, String> query(HttpExchange exchange) {
		String raw = exchange.getRequestURI().getRawQuery();
		return raw == null ? Map.of()
				: Arrays.stream(raw.split("&"))
					.map(pair -> pair.split("=", 2))
					.collect(Collectors.toMap(pair -> pair[0],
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
