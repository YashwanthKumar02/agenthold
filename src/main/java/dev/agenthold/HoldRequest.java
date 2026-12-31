package dev.agenthold;

import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/** taskId is optional: it groups holds that must be undone together. */
public record HoldRequest(@NotNull UUID budgetId, @Size(min = 1, max = 200) String taskId,
		@NotBlank @Size(max = 200) String agentId, @NotBlank @Size(max = 200) String action,
		@NotBlank @Size(max = 200) String target, @Positive long amount) {
}
