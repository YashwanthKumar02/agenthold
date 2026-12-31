package dev.agenthold;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "provider.url=http://localhost:1")
@AutoConfigureMockMvc
class ApiTests {

	@Autowired
	MockMvcTester mvc;

	@Autowired
	HoldService holds;

	@Test
	void authorizeThenCaptureThenVoid() {
		UUID budgetId = holds.createBudget("api", "INR", 1_000).id();

		assertThat(authorize("k", budgetId, 400)).hasStatus(201)
			.bodyJson()
			.extractingPath("$.status")
			.isEqualTo("AUTHORIZED");

		// Same key returns the same hold, which gives us its id.
		UUID id = holds.authorize("k", new HoldRequest(budgetId, null, "bot", "refund", "order-91", 400)).id();
		assertThat(mvc.post().uri("/holds/{id}/capture", id)).hasStatus(202);
		assertThat(mvc.post().uri("/holds/{id}/capture", id)).hasStatus(202);
		assertThat(mvc.post().uri("/holds/{id}/void", id)).hasStatus(409);
		assertThat(mvc.get().uri("/budgets/{id}", budgetId)).bodyJson().extractingPath("$.held").isEqualTo(400);
	}

	@Test
	void badRequestsAreRejected() {
		UUID budgetId = holds.createBudget("bad", "INR", 1_000).id();

		assertThat(authorize("k", budgetId, -5)).hasStatus(400);
		assertThat(authorize(" ", budgetId, 5)).hasStatus(400);
		assertThat(authorize("k", budgetId, 1_001)).hasStatus(409);
		assertThat(authorize("k", UUID.randomUUID(), 5)).hasStatus(404);
		assertThat(mvc.post().uri("/holds/{id}/capture", UUID.randomUUID())).hasStatus(404);
		assertThat(mvc.post().uri("/tasks/{id}/undo", "no-such-task")).hasStatus(404);
	}

	private MvcTestResult authorize(String key, UUID budgetId, long amount) {
		return mvc.post()
			.uri("/holds")
			.header("Idempotency-Key", key)
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"budgetId":"%s","agentId":"bot","action":"refund","target":"order-91","amount":%d}"""
				.formatted(budgetId, amount))
			.exchange();
	}

}
