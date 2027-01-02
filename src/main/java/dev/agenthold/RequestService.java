package dev.agenthold;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.server.ResponseStatusException;

/** What takes more than one transaction: asking the provider before a hold is made, and undoing a whole task. */
@Service
@Validated
public class RequestService {

	private final HoldService holds;

	private final Connector connector;

	RequestService(HoldService holds, Connector connector) {
		this.holds = holds;
		this.connector = connector;
	}

	public Hold request(Caller caller, String idempotencyKey, @Valid HoldRequest request) {
		connector.check(caller, request, holds.budget(caller, request.budgetId()).currency());
		return holds.authorize(caller, idempotencyKey, request);
	}

	/**
	 * Undoes what can be undone. A hold that comes back CAPTURED was finished and cannot be taken back. One
	 * transaction per hold: if this stops halfway, calling it again finishes the job.
	 */
	public List<Hold> undoTask(Caller caller, String taskId) {
		return holds.taskHolds(caller, taskId).stream().map(id -> undoIfPossible(caller, id)).toList();
	}

	private Hold undoIfPossible(Caller caller, UUID id) {
		try {
			return holds.undo(caller, id);
		}
		catch (ResponseStatusException e) {
			if (e.getStatusCode() != HttpStatus.CONFLICT) {
				throw e;
			}
			return holds.hold(caller, id);
		}
	}

}
