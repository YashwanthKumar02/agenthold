package dev.agenthold;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** Who may do what, over HTTP and MCP. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "provider.url=http://localhost:1")
@AutoConfigureMockMvc
class ApiTests {

	static final String BOT = "acme.bot.agent";

	static final String APPROVER = "acme.asha.approver";

	@Autowired
	MockMvcTester mvc;

	@Autowired
	HoldService holds;

	UUID budgetId;

	@BeforeEach
	void setUp() {
		budgetId = holds.createBudget(new Caller("acme", "admin", true), "api", "INR", 1_000, 500).id();
	}

	@Test
	void authorizeThenCaptureThenVoid() {
		assertThat(authorize(BOT, "k", budgetId, 400)).hasStatus(201)
			.bodyJson()
			.extractingPath("$.agentId")
			.isEqualTo("bot");
		UUID id = idOf("k", 400);

		assertThat(post(BOT, "/api/holds/" + id + "/capture")).hasStatus(202);
		assertThat(post(BOT, "/api/holds/" + id + "/capture")).hasStatus(202);
		assertThat(post(BOT, "/api/holds/" + id + "/void")).hasStatus(409);
		assertThat(get(BOT, "/api/budgets/" + budgetId)).bodyJson().extractingPath("$.held").isEqualTo(400);
	}

	@Test
	void badRequestsAreRejected() {
		assertThat(authorize(BOT, "k", budgetId, -5)).hasStatus(400);
		assertThat(authorize(BOT, " ", budgetId, 5)).hasStatus(400);
		assertThat(authorize(BOT, "k", budgetId, 1_001)).hasStatus(409);
		assertThat(authorize(BOT, "k", UUID.randomUUID(), 5)).hasStatus(404);
		assertThat(post(BOT, "/api/holds/" + UUID.randomUUID() + "/capture")).hasStatus(404);
		assertThat(post(BOT, "/api/tasks/no-such-task/undo")).hasStatus(404);
	}

	@Test
	void largeHoldWaitsForAnApprover() {
		authorize(BOT, "big", budgetId, 501);
		UUID id = idOf("big", 501);
		String hold = "/api/holds/" + id;

		assertThat(post(BOT, hold + "/capture")).hasStatus(409);
		assertThat(post(BOT, hold + "/approve")).hasStatus(403);
		assertThat(get(APPROVER, "/api/holds?status=AWAITING_APPROVAL")).bodyText().contains(id.toString());
		assertThat(post(APPROVER, hold + "/approve")).hasStatusOk()
			.bodyJson()
			.extractingPath("$.decidedBy")
			.isEqualTo("asha");
		assertThat(post(APPROVER, hold + "/deny")).hasStatus(409);
		assertThat(post(BOT, hold + "/capture")).hasStatus(202);
	}

	@Test
	void deniedHoldGivesTheMoneyBack() {
		authorize(BOT, "big", budgetId, 501);
		UUID id = idOf("big", 501);

		assertThat(post(APPROVER, "/api/holds/" + id + "/deny")).hasStatusOk();
		assertThat(post(BOT, "/api/holds/" + id + "/capture")).hasStatus(409);
		assertThat(get(BOT, "/api/budgets/" + budgetId)).bodyJson().extractingPath("$.available").isEqualTo(1_000);
	}

	@Test
	void nobodyApprovesTheirOwnRequest() {
		authorize("acme.asha.agent", "own", budgetId, 501);
		UUID id = holds.authorize(new Caller("acme", "asha", false), "own", request(501)).id();

		assertThat(post(APPROVER, "/api/holds/" + id + "/approve")).hasStatus(403);
	}

	@Test
	void otherTenantsAndOtherAgentsSeeNothing() {
		authorize(BOT, "k", budgetId, 501);
		String hold = "/api/holds/" + idOf("k", 501);

		for (String stranger : new String[] { "globex.bot.agent", "acme.other-bot.agent" }) {
			assertThat(get(stranger, hold)).hasStatus(404);
			assertThat(post(stranger, hold + "/capture")).hasStatus(404);
			assertThat(post(stranger, hold + "/void")).hasStatus(404);
			assertThat(post(stranger, hold + "/undo")).hasStatus(404);
			assertThat(get(stranger, "/api/holds?status=AWAITING_APPROVAL")).bodyText().isEqualTo("[]");
		}
		assertThat(post("globex.gita.approver", hold + "/approve")).hasStatus(404);
		assertThat(get("globex.bot.agent", "/api/budgets/" + budgetId)).hasStatus(404);
		assertThat(authorize("globex.bot.agent", "k", budgetId, 5)).hasStatus(404);
		// Knowing another agent's key must not reveal its hold.
		assertThat(authorize("acme.other-bot.agent", "k", budgetId, 501)).hasStatus(422);
	}

	@Test
	void meListsRolesSoThePageKnowsWhatToShow() {
		assertThat(get(APPROVER, "/api/me")).hasStatusOk()
			.bodyJson()
			.isLenientlyEqualTo("""
					{"name":"asha","tenantId":"acme","roles":["approver"]}""");
	}

	@Test
	void everythingNeedsSigningIn() {
		assertThat(mvc.get().uri("/api/budgets")).hasStatus(401);
		assertThat(mvc.post().uri("/mcp")).hasStatus(401);
		assertThat(get("broken", "/api/budgets")).hasStatus(401);
		assertThat(mvc.get().uri("/").accept(MediaType.TEXT_HTML)).hasStatus(302);
		assertThat(post(BOT, "/api/budgets")).hasStatus(403);
		assertThat(get(BOT, "/api/mismatches")).hasStatus(403);
		assertThat(get(APPROVER, "/mcp")).hasStatus(403);
	}

	@Test
	void signedInPersonNeedsACsrfTokenToApprove() {
		authorize(BOT, "big", budgetId, 501);
		String approve = "/api/holds/" + idOf("big", 501) + "/approve";
		var asha = oidcLogin().idToken(token -> token.claim("tenant", "acme").subject("asha"))
			.authorities(new SimpleGrantedAuthority("ROLE_approver"));

		assertThat(mvc.post().uri(approve).with(asha)).hasStatus(403);
		assertThat(mvc.post().uri(approve).with(asha).with(csrf())).hasStatusOk();
	}

	@Test
	void agentCanWorkThroughMcp() {
		assertThat(mcp("globex.bot.agent", "list_budgets", "{}")).hasStatusOk()
			.bodyText()
			.doesNotContain(budgetId.toString());
		assertThat(mcp(BOT, "list_budgets", "{}")).hasStatusOk().bodyText().contains(budgetId.toString());

		String request = """
				{"idempotencyKey":"m","budgetId":"%s","action":"refund","target":"order-91","amount":%d}""";
		assertThat(mcp(BOT, "request_hold", request.formatted(budgetId, 400))).bodyText().contains("AUTHORIZED");
		assertThat(mcp(BOT, "request_hold", request.formatted(budgetId, -400))).bodyText()
			.contains("\"isError\":true");
		assertThat(holds.budget(new Caller("acme", "bot", false), budgetId).held()).isEqualTo(400);
		assertThat(mcp(BOT, "capture_hold", "{\"holdId\":\"%s\"}".formatted(idOf("m", 400)))).bodyText()
			.contains("CAPTURE_PENDING");
	}

	private MvcTestResult mcp(String token, String tool, String arguments) {
		return mvc.post()
			.uri("/mcp")
			.header("Authorization", "Bearer " + token)
			.accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"%s","arguments":%s}}"""
				.formatted(tool, arguments))
			.exchange();
	}

	private MvcTestResult get(String token, String uri) {
		return mvc.get().uri(uri).header("Authorization", "Bearer " + token).exchange();
	}

	private MvcTestResult post(String token, String uri) {
		return mvc.post().uri(uri).header("Authorization", "Bearer " + token).exchange();
	}

	private MvcTestResult authorize(String token, String key, UUID budget, long amount) {
		return mvc.post()
			.uri("/api/holds")
			.header("Authorization", "Bearer " + token)
			.header("Idempotency-Key", key)
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"budgetId":"%s","action":"refund","target":"order-91","amount":%d}""".formatted(budget, amount))
			.exchange();
	}

	/** Same key and request return the same hold, which gives us its id. */
	private UUID idOf(String key, long amount) {
		return holds.authorize(new Caller("acme", "bot", false), key, request(amount)).id();
	}

	private HoldRequest request(long amount) {
		return new HoldRequest(budgetId, null, "refund", "order-91", amount);
	}

}
