package dev.agenthold;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/** The smallest provider API AgentHold can work with. FakeProvider in the tests implements it. */
@Component
@ConditionalOnProperty(name = "agenthold.provider", havingValue = "http")
class HttpConnector implements Connector {

	private record Row(UUID reference, Kind kind, long amount) {
	}

	private final RestClient http;

	HttpConnector(RestClient.Builder builder, @Value("${provider.url}") String url) {
		this.http = builder.baseUrl(url).requestFactory(requests(Duration.ofSeconds(2))).build();
	}

	static JdkClientHttpRequestFactory requests(Duration readTimeout) {
		var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(2))
			.build());
		factory.setReadTimeout(readTimeout);
		return factory;
	}

	@Override
	public boolean send(Hold hold, Kind kind) {
		try {
			http.post()
				.uri("/transactions?reference={id}&kind={kind}&action={action}&target={target}&amount={amount}",
						hold.id(), kind, hold.action(), hold.target(), hold.amount())
				.retrieve()
				.toBodilessEntity();
			return true;
		}
		catch (HttpClientErrorException.UnprocessableContent refused) {
			return false;
		}
	}

	@Override
	public List<Transaction> transactions(Hold hold) {
		return list("/transactions?reference={id}", hold.id());
	}

	// shortcut: reads the whole history, page by date once it is too big for one response
	@Override
	public List<Transaction> transactionsSince(Instant start) {
		return list("/transactions");
	}

	private List<Transaction> list(String uri, Object... values) {
		List<Row> rows = http.get().uri(uri, values).retrieve().body(new ParameterizedTypeReference<>() {
		});
		return rows.stream().map(row -> new Transaction(row.reference(), row.kind(), row.amount(), false)).toList();
	}

}
