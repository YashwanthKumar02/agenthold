package dev.agenthold;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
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

	/** Opens for a minute once half of the last 100 calls gave no clear answer. */
	private final CircuitBreaker breaker = CircuitBreaker.ofDefaults("provider");

	ProviderClient(RestClient.Builder builder, @Value("${provider.url}") String url) {
		var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(2))
			.build());
		factory.setReadTimeout(Duration.ofSeconds(2));
		this.http = builder.baseUrl(url).requestFactory(factory).build();
	}

	/** False while the provider looks down. After true, call either send or skip. */
	boolean ready() {
		return breaker.tryAcquirePermission();
	}

	void skip() {
		breaker.releasePermission();
	}

	/** True if done, false if refused, empty if we cannot tell. Never retried here. */
	Optional<Boolean> send(Hold hold, Kind kind) {
		long start = System.nanoTime();
		try {
			http.post()
				.uri("/transactions?reference={id}&kind={kind}&action={action}&target={target}&amount={amount}",
						hold.id(), kind, hold.action(), hold.target(), hold.amount())
				.retrieve()
				.toBodilessEntity();
			breaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
			return Optional.of(true);
		}
		catch (HttpClientErrorException.UnprocessableContent refused) {
			breaker.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
			return Optional.of(false);
		}
		catch (RestClientException unclear) {
			breaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, unclear);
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
