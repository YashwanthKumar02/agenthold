package dev.agenthold;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.OffsetDateTime;
import java.util.UUID;

import dev.agenthold.Connector.Kind;
import dev.agenthold.Hold.Status;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class ProviderClientTests {

	@Test
	void stopsCallingAProviderThatIsDown() {
		var provider = new ProviderClient(new HttpConnector(RestClient.builder(), "http://localhost:1"));
		var now = OffsetDateTime.now();
		var hold = new Hold(UUID.randomUUID(), "acme", UUID.randomUUID(), null, "bot", "refund", "order-91", 100,
				null, Status.CAPTURE_UNKNOWN, false, null, null, now, now, now);

		for (int i = 0; i < 100; i++) {
			assertThat(provider.ready()).isTrue();
			assertThat(provider.send(hold, Kind.EXECUTE)).isEmpty();
		}
		assertThat(provider.ready()).isFalse();
	}

	@Test
	void holdStaysPendingWhileTheProviderIsDown() {
		var holds = mock(HoldService.class);
		var provider = mock(ProviderClient.class);

		new CaptureWorker(holds, provider, CaptureWorker.Queue.POSTGRES).work(UUID.randomUUID());

		verifyNoInteractions(holds);
	}

}
