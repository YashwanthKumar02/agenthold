package dev.agenthold;

import jakarta.validation.Valid;
import org.springframework.stereotype.Service;
import org.springframework.validation.annotation.Validated;

/** The way in for every new request. Asks the provider about it before any budget is locked. */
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

}
