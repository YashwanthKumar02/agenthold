package dev.agenthold;

import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ApiController {

	record NewBudget(@NotBlank @Size(max = 200) String name,
			@NotNull @Pattern(regexp = "[A-Z]{3}") String currency, @Positive long amount) {
	}

	record NewHold(@NotNull UUID budgetId, @NotBlank @Size(max = 200) String agentId,
			@NotBlank @Size(max = 200) String action, @NotBlank @Size(max = 200) String target,
			@Positive long amount) {
	}

	private final HoldService holds;

	ApiController(HoldService holds) {
		this.holds = holds;
	}

	@PostMapping("/budgets")
	@ResponseStatus(HttpStatus.CREATED)
	Budget createBudget(@Valid @RequestBody NewBudget request) {
		return holds.createBudget(request.name(), request.currency(), request.amount());
	}

	@GetMapping("/budgets/{id}")
	Budget budget(@PathVariable UUID id) {
		return holds.budget(id);
	}

	@PostMapping("/holds")
	@ResponseStatus(HttpStatus.CREATED)
	Hold authorize(@RequestHeader("Idempotency-Key") @NotBlank @Size(max = 200) String idempotencyKey,
			@Valid @RequestBody NewHold request) {
		return holds.authorize(request.budgetId(), idempotencyKey, request.agentId(), request.action(),
				request.target(), request.amount());
	}

	@GetMapping("/holds/{id}")
	Hold hold(@PathVariable UUID id) {
		return holds.hold(id);
	}

	@PostMapping("/holds/{id}/capture")
	Hold capture(@PathVariable UUID id) {
		return holds.capture(id);
	}

	@PostMapping("/holds/{id}/void")
	Hold voidHold(@PathVariable UUID id) {
		return holds.voidHold(id);
	}

}
