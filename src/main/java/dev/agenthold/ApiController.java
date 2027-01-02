package dev.agenthold;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class ApiController {

	record NewBudget(@NotBlank @Size(max = 200) String name,
			@NotNull @Pattern(regexp = "[A-Z]{3}") String currency, @Positive long amount,
			@NotNull @PositiveOrZero Long approvalAbove) {
	}

	record Me(String name, String tenantId, List<String> roles) {
	}

	private final HoldService holds;

	private final RequestService requests;

	private final Reconciler reconciler;

	ApiController(HoldService holds, RequestService requests, Reconciler reconciler) {
		this.holds = holds;
		this.requests = requests;
		this.reconciler = reconciler;
	}

	@PostMapping("/budgets")
	@ResponseStatus(HttpStatus.CREATED)
	Budget createBudget(@Valid @RequestBody NewBudget request) {
		return holds.createBudget(Caller.current(), request.name(), request.currency(), request.amount(),
				request.approvalAbove());
	}

	@GetMapping("/me")
	Me me(Authentication authentication) {
		Caller caller = Caller.current();
		var roles = authentication.getAuthorities()
			.stream()
			.map(GrantedAuthority::getAuthority)
			.filter(role -> role.startsWith("ROLE_"))
			.map(role -> role.substring("ROLE_".length()))
			.toList();
		return new Me(caller.name(), caller.tenantId(), roles);
	}

	@GetMapping("/budgets")
	List<Budget> budgets() {
		return holds.budgets(Caller.current());
	}

	@GetMapping("/budgets/{id}")
	Budget budget(@PathVariable UUID id) {
		return holds.budget(Caller.current(), id);
	}

	@PostMapping("/holds")
	@ResponseStatus(HttpStatus.CREATED)
	Hold authorize(@RequestHeader("Idempotency-Key") @NotBlank @Size(max = 200) String idempotencyKey,
			@Valid @RequestBody HoldRequest request) {
		return requests.request(Caller.current(), idempotencyKey, request);
	}

	@GetMapping("/holds/{id}")
	Hold hold(@PathVariable UUID id) {
		return holds.hold(Caller.current(), id);
	}

	@GetMapping("/holds")
	List<Hold> holds(@RequestParam Hold.Status status) {
		return holds.holds(Caller.current(), status);
	}

	@PostMapping("/holds/{id}/approve")
	Hold approve(@PathVariable UUID id) {
		return holds.approve(Caller.current(), id);
	}

	@PostMapping("/holds/{id}/deny")
	Hold deny(@PathVariable UUID id) {
		return holds.deny(Caller.current(), id);
	}

	@PostMapping("/holds/{id}/capture")
	@ResponseStatus(HttpStatus.ACCEPTED)
	Hold capture(@PathVariable UUID id) {
		return holds.capture(Caller.current(), id);
	}

	@PostMapping("/holds/{id}/void")
	Hold voidHold(@PathVariable UUID id) {
		return holds.voidHold(Caller.current(), id);
	}

	@PostMapping("/holds/{id}/undo")
	@ResponseStatus(HttpStatus.ACCEPTED)
	Hold undo(@PathVariable UUID id) {
		return holds.undo(Caller.current(), id);
	}

	/** One transaction per hold: if this stops halfway, calling it again finishes the job. */
	@PostMapping("/tasks/{taskId}/undo")
	@ResponseStatus(HttpStatus.ACCEPTED)
	List<Hold> undoTask(@PathVariable String taskId) {
		Caller caller = Caller.current();
		return holds.taskHolds(caller, taskId).stream().map(id -> holds.undo(caller, id)).toList();
	}

	@GetMapping("/mismatches")
	List<Reconciler.Mismatch> mismatches() {
		return reconciler.mismatches(Caller.current());
	}

}
