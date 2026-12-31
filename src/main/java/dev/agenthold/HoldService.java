package dev.agenthold;

import java.util.List;
import java.util.UUID;

import dev.agenthold.Hold.Status;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Every method locks the hold row before the budget row, so concurrent calls cannot deadlock. */
@Service
public class HoldService {

	private final JdbcClient jdbc;

	HoldService(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Transactional
	public Budget createBudget(String name, String currency, long amount) {
		UUID id = jdbc.sql("insert into budget (name, currency, available) values (?, ?, ?) returning id")
			.params(name, currency, amount)
			.query(UUID.class)
			.single();
		record(id, null, "FUNDING", "AVAILABLE", amount);
		return budget(id);
	}

	public Budget budget(UUID id) {
		return jdbc.sql("select * from budget where id = ?")
			.param(id)
			.query(Budget.class)
			.optional()
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Budget not found"));
	}

	public Hold hold(UUID id) {
		return jdbc.sql("select * from hold where id = ?")
			.param(id)
			.query(Hold.class)
			.optional()
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Hold not found"));
	}

	@Transactional
	public Hold authorize(UUID budgetId, String idempotencyKey, String agentId, String action, String target,
			long amount) {
		budget(budgetId);
		// A concurrent request with the same key waits here until the first one commits or rolls back.
		var inserted = jdbc.sql("""
				insert into hold (budget_id, idempotency_key, agent_id, action, target, amount)
				values (?, ?, ?, ?, ?, ?)
				on conflict (budget_id, idempotency_key) do nothing
				returning *""")
			.params(budgetId, idempotencyKey, agentId, action, target, amount)
			.query(Hold.class)
			.optional();
		if (inserted.isEmpty()) {
			return replay(budgetId, idempotencyKey, agentId, action, target, amount);
		}

		// Check and reserve in one statement: a separate read would let two agents spend the same money.
		int reserved = jdbc
			.sql("update budget set available = available - :amount, held = held + :amount "
					+ "where id = :id and available >= :amount")
			.param("amount", amount)
			.param("id", budgetId)
			.update();
		if (reserved == 0) {
			// Rolls back the hold too, so the same key can be retried once budget frees up.
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Insufficient budget");
		}
		record(budgetId, inserted.get().id(), "AVAILABLE", "HELD", amount);
		return inserted.get();
	}

	@Transactional
	public Hold capture(UUID id) {
		return close(id, Status.CAPTURED);
	}

	@Transactional
	public Hold voidHold(UUID id) {
		return close(id, Status.VOIDED);
	}

	@Transactional
	public void expire(UUID id) {
		transition(id, Status.EXPIRED);
	}

	List<UUID> overdueHolds() {
		return jdbc.sql("select id from hold where status = 'AUTHORIZED' and expires_at <= now() "
				+ "order by expires_at limit 500")
			.query(UUID.class)
			.list();
	}

	private Hold close(UUID id, Status to) {
		boolean moved = transition(id, to);
		Hold hold = hold(id);
		// Already in the requested state means the caller is retrying, so repeat the answer.
		if (!moved && hold.status() != to) {
			String state = hold.status() == Status.AUTHORIZED ? "EXPIRED" : hold.status().name();
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Hold is already " + state);
		}
		return hold;
	}

	/** Moves an open hold to its final state exactly once; false if it was not open for that move. */
	private boolean transition(UUID id, Status to) {
		var moved = jdbc.sql("""
				update hold set status = :to
				where id = :id and status = 'AUTHORIZED' and (expires_at <= now()) = :overdue
				returning *""")
			.param("to", to.name())
			.param("id", id)
			.param("overdue", to == Status.EXPIRED)
			.query(Hold.class)
			.optional();
		moved.ifPresent(hold -> {
			String account = to == Status.CAPTURED ? "SPENT" : "AVAILABLE";
			String column = account.toLowerCase();
			jdbc.sql("update budget set held = held - :amount, " + column + " = " + column
					+ " + :amount where id = :id")
				.param("amount", hold.amount())
				.param("id", hold.budgetId())
				.update();
			record(hold.budgetId(), hold.id(), "HELD", account, hold.amount());
		});
		return moved.isPresent();
	}

	private Hold replay(UUID budgetId, String idempotencyKey, String agentId, String action, String target,
			long amount) {
		Hold hold = jdbc.sql("select * from hold where budget_id = ? and idempotency_key = ?")
			.params(budgetId, idempotencyKey)
			.query(Hold.class)
			.single();
		if (!hold.agentId().equals(agentId) || !hold.action().equals(action) || !hold.target().equals(target)
				|| hold.amount() != amount) {
			throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
					"Idempotency-Key was already used for a different request");
		}
		return hold;
	}

	private void record(UUID budgetId, UUID holdId, String debit, String credit, long amount) {
		jdbc.sql("insert into ledger_entry (budget_id, hold_id, debit_account, credit_account, amount) "
				+ "values (?, ?, ?, ?, ?)")
			.params(budgetId, holdId, debit, credit, amount)
			.update();
	}

}
