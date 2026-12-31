package dev.agenthold;

import java.util.List;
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
import org.springframework.web.server.ResponseStatusException;

@RestController
class ApiController {

	record NewBudget(@NotBlank @Size(max = 200) String name,
			@NotNull @Pattern(regexp = "[A-Z]{3}") String currency, @Positive long amount) {
	}

	private final HoldService holds;

	private final Reconciler reconciler;

	ApiController(HoldService holds, Reconciler reconciler) {
		this.holds = holds;
		this.reconciler = reconciler;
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
			@Valid @RequestBody HoldRequest request) {
		return holds.authorize(idempotencyKey, request);
	}

	@GetMapping("/holds/{id}")
	Hold hold(@PathVariable UUID id) {
		return holds.hold(id);
	}

	@PostMapping("/holds/{id}/capture")
	@ResponseStatus(HttpStatus.ACCEPTED)
	Hold capture(@PathVariable UUID id) {
		return holds.capture(id);
	}

	@PostMapping("/holds/{id}/void")
	Hold voidHold(@PathVariable UUID id) {
		return holds.voidHold(id);
	}

	@PostMapping("/holds/{id}/undo")
	@ResponseStatus(HttpStatus.ACCEPTED)
	Hold undo(@PathVariable UUID id) {
		return holds.undo(id);
	}

	/** One transaction per hold: if this stops halfway, calling it again finishes the job. */
	@PostMapping("/tasks/{taskId}/undo")
	@ResponseStatus(HttpStatus.ACCEPTED)
	List<Hold> undoTask(@PathVariable String taskId) {
		List<UUID> ids = holds.taskHolds(taskId);
		if (ids.isEmpty()) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Task not found");
		}
		return ids.stream().map(holds::undo).toList();
	}

	@GetMapping("/mismatches")
	List<Reconciler.Mismatch> mismatches() {
		return reconciler.mismatches();
	}

}
