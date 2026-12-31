package dev.agenthold;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
class ProviderClient {

	enum Kind {
		EXECUTE, REVERSE
	}

	record Transaction(UUID reference, Kind kind, long amount) {
	}

	private final RestClient http;

	ProviderClient(@Value("${provider.url}") String url) {
		var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(2))
			.build());
		factory.setReadTimeout(Duration.ofSeconds(2));
		this.http = RestClient.builder().baseUrl(url).requestFactory(factory).build();
	}

	/** True if done, false if refused, empty if we cannot tell. Never retried here. */
	Optional<Boolean> send(Hold hold, Kind kind) {
		try {
			http.post()
				.uri("/transactions?reference={id}&kind={kind}&action={action}&target={target}&amount={amount}",
						hold.id(), kind, hold.action(), hold.target(), hold.amount())
				.retrieve()
				.toBodilessEntity();
			return Optional.of(true);
		}
		catch (HttpClientErrorException.UnprocessableContent refused) {
			return Optional.of(false);
		}
		catch (RestClientException unclear) {
			return Optional.empty();
		}
	}

	List<Transaction> transactions(UUID reference) {
		return http.get()
			.uri("/transactions?reference={id}", reference)
			.retrieve()
			.body(new ParameterizedTypeReference<>() {
			});
	}

	List<Transaction> allTransactions() {
		return http.get().uri("/transactions").retrieve().body(new ParameterizedTypeReference<>() {
		});
	}

}
