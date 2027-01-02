package dev.agenthold;

import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * taskId is optional: it groups holds that must be undone together. The reason is optional too, and is shown to the
 * person who decides.
 */
public record HoldRequest(@NotNull UUID budgetId, @Size(min = 1, max = 200) String taskId,
		@NotBlank @Size(max = 200) String action, @NotBlank @Size(max = 200) String target,
		@Positive long amount, @Size(max = 1000) String reason) {

	/** The reason may differ, because an agent can word it differently when it tries again. */
	boolean sameAs(Hold hold) {
		return equals(new HoldRequest(hold.budgetId(), hold.taskId(), hold.action(), hold.target(), hold.amount(),
				reason));
	}

}
