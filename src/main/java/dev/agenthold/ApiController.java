package dev.agenthold;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class ApiController {

	/** Far above any real budget, and far below where adding amounts together could overflow. */
	private static final long MAX_AMOUNT = 1_000_000_000_000_000L;

	record NewBudget(@NotBlank @Size(max = 200) String name,
			@NotNull @Pattern(regexp = "[A-Z]{3}") String currency, @Positive @Max(MAX_AMOUNT) long amount,
			@NotNull @PositiveOrZero Long approvalAbove, @NotNull @Size(max = 100) List<@Valid @NotNull Rule> rules) {
	}

	record TopUp(@Positive @Max(MAX_AMOUNT) long amount) {
	}

	record NewRules(@NotNull @Size(max = 100) List<@Valid @NotNull Rule> rules) {
	}

	record NewTrial(@NotNull @Size(max = 100) List<@Valid @NotNull Rule> rules, @Min(1) @Max(90) int days) {
	}

	record Me(String name, String tenantId, List<String> roles) {
	}

	private final HoldService holds;

	private final RequestService requests;

	private final RuleService rules;

	private final Reconciler reconciler;

	ApiController(HoldService holds, RequestService requests, RuleService rules, Reconciler reconciler) {
		this.holds = holds;
		this.requests = requests;
		this.rules = rules;
		this.reconciler = reconciler;
	}

	@PostMapping("/budgets")
	@ResponseStatus(HttpStatus.CREATED)
	Budget createBudget(@Valid @RequestBody NewBudget request) {
		return holds.createBudget(Caller.current(), request.name(), request.currency(), request.amount(),
				request.approvalAbove(), request.rules());
	}

	@PostMapping("/budgets/{id}/top-up")
	Budget topUp(@PathVariable UUID id, @RequestHeader("Idempotency-Key") String idempotencyKey,
			@Valid @RequestBody TopUp request) {
		return holds.topUp(Caller.current(), id, idempotencyKey, request.amount());
	}

	@PostMapping("/budgets/{id}/close")
	Budget closeBudget(@PathVariable UUID id) {
		return holds.closeBudget(Caller.current(), id);
	}

	@GetMapping("/budgets/{id}/rules")
	List<Rule> rules(@PathVariable UUID id) {
		return rules.rules(holds.budget(Caller.current(), id).id());
	}

	@PutMapping("/budgets/{id}/rules")
	List<Rule> replaceRules(@PathVariable UUID id, @Valid @RequestBody NewRules request) {
		Caller caller = Caller.current();
		rules.replace(caller, holds.budget(caller, id).id(), request.rules());
		return rules.rules(id);
	}

	@PostMapping("/budgets/{id}/rules/trial")
	RuleService.Trial tryRules(@PathVariable UUID id, @Valid @RequestBody NewTrial request) {
		return rules.tryOn(holds.budget(Caller.current(), id).id(), request.rules(), request.days());
	}

	@GetMapping("/agents")
	List<String> agents() {
		return holds.agents(Caller.current());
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

	@GetMapping("/holds/{id}/context")
	RequestService.Context context(@PathVariable UUID id) {
		return requests.context(Caller.current(), id);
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

	@PostMapping("/tasks/{taskId}/undo")
	@ResponseStatus(HttpStatus.ACCEPTED)
	List<Hold> undoTask(@PathVariable String taskId) {
		return requests.undoTask(Caller.current(), taskId);
	}

	@GetMapping("/mismatches")
	List<Reconciler.Mismatch> mismatches() {
		return reconciler.mismatches(Caller.current());
	}

}
