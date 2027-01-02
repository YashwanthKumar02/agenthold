package dev.agenthold;

import java.util.List;
import java.util.UUID;

import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

/** The same operations as the REST API, for agents. An agent cannot approve anything here. */
@Component
class McpTools {

	private final HoldService holds;

	private final RequestService requests;

	McpTools(HoldService holds, RequestService requests) {
		this.holds = holds;
		this.requests = requests;
	}

	@McpTool(name = "list_budgets", description = "List the budgets you can spend from. Amounts are in minor units. Limits may apply to each request and day")
	List<Budget> listBudgets() {
		return holds.budgets(Caller.current());
	}

	@McpTool(name = "request_hold", description = """
			Ask permission to do something that costs money. This reserves the amount but does not do it yet. \
			If the status is AWAITING_APPROVAL a person must decide first: check later with get_hold. \
			If it is AUTHORIZED, call capture_hold to do it.""")
	Hold requestHold(
			@McpToolParam(description = "A unique key for this request. Reuse it only to retry the same request") String idempotencyKey,
			@McpToolParam(description = "Id from list_budgets") UUID budgetId,
			@McpToolParam(description = "Groups holds that should be undone together", required = false) String taskId,
			@McpToolParam(description = "What to do, for example refund") String action,
			@McpToolParam(description = "What to do it to, for example order-91. For Stripe, the payment id, such as pi_123") String target,
			@McpToolParam(description = "Amount in minor units, such as paise or cents") long amount,
			@McpToolParam(description = "Why this is needed, for the person who may have to approve it. Include what they need to decide, not secrets", required = false) String reason) {
		return requests.request(Caller.current(), idempotencyKey,
				new HoldRequest(budgetId, taskId, action, target, amount, reason));
	}

	@McpTool(name = "get_hold", description = "Get the current status of a hold")
	Hold getHold(@McpToolParam(description = "Hold id") UUID holdId) {
		return holds.hold(Caller.current(), holdId);
	}

	@McpTool(name = "capture_hold", description = """
			Carry out an AUTHORIZED hold. It runs in the background, not before runAt, and undo_hold can stop it \
			until then: use get_hold until the status is CAPTURED \
			or FAILED. CAPTURE_UNKNOWN means the result is still being checked, so do not request it again.""")
	Hold captureHold(@McpToolParam(description = "Hold id") UUID holdId) {
		return holds.capture(Caller.current(), holdId);
	}

	@McpTool(name = "undo_hold", description = "Release a hold, stop it before runAt, or reverse it if the provider allows that")
	Hold undoHold(@McpToolParam(description = "Hold id") UUID holdId) {
		return holds.undo(Caller.current(), holdId);
	}

	@McpTool(name = "undo_task", description = "Undo every hold in a task, newest first. Any that stay CAPTURED could not be undone. Safe to call again")
	List<Hold> undoTask(@McpToolParam(description = "Task id") String taskId) {
		return requests.undoTask(Caller.current(), taskId);
	}

}
