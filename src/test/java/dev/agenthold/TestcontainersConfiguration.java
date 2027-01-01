package dev.agenthold;

import java.util.List;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

	@Bean
	@ServiceConnection
	PostgreSQLContainer postgresContainer() {
		return new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));
	}

	@Bean
	@ServiceConnection
	KafkaContainer kafkaContainer() {
		return new KafkaContainer(DockerImageName.parse("apache/kafka:4.1.1"));
	}

	/** Test tokens look like "tenant.name.role", so tests need no identity provider. */
	@Bean
	JwtDecoder jwtDecoder() {
		return token -> {
			String[] parts = token.split("\\.");
			if (parts.length != 3) {
				throw new BadJwtException("Not a test token");
			}
			return Jwt.withTokenValue(token)
				.header("alg", "none")
				.claim("tenant", parts[0])
				.claim("preferred_username", parts[1])
				.claim("roles", List.of(parts[2]))
				.build();
		};
	}

	/** Replaces the real one, which contacts the identity provider at startup. */
	@Bean
	ClientRegistrationRepository clientRegistrationRepository() {
		return new InMemoryClientRegistrationRepository(CommonOAuth2Provider.GITHUB.getBuilder("idp")
			.clientId("test")
			.clientSecret("test")
			.build());
	}

}
