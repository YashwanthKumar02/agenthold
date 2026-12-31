package dev.agenthold;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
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
		return find("select * from hold where id = ?", id);
	}

	/** Newest first, because a task is undone in the opposite order to how it was done. */
	public List<UUID> taskHolds(String taskId) {
		return jdbc.sql("select id from hold where task_id = ? order by created_at desc")
			.param(taskId)
			.query(UUID.class)
			.list();
	}

	@Transactional
	public Hold authorize(String idempotencyKey, HoldRequest request) {
		budget(request.budgetId());
		// A concurrent request with the same key waits here until the first one commits or rolls back.
		var inserted = jdbc.sql("""
				insert into hold (budget_id, idempotency_key, task_id, agent_id, action, target, amount)
				values (?, ?, ?, ?, ?, ?, ?)
				on conflict (budget_id, idempotency_key) do nothing
				returning *""")
			.params(request.budgetId(), idempotencyKey, request.taskId(), request.agentId(), request.action(),
					request.target(), request.amount())
			.query(Hold.class)
			.optional();
		if (inserted.isEmpty()) {
			return replay(idempotencyKey, request);
		}

		// Check and reserve in one statement: a separate read would let two agents spend the same money.
		int reserved = jdbc
			.sql("update budget set available = available - :amount, held = held + :amount "
					+ "where id = :id and available >= :amount")
			.param("amount", request.amount())
			.param("id", request.budgetId())
			.update();
		if (reserved == 0) {
			// Rolls back the hold too, so the same key can be retried once budget frees up.
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Insufficient budget");
		}
		record(request.budgetId(), inserted.get().id(), "AVAILABLE", "HELD", request.amount());
		return inserted.get();
	}

	/** Queues the action. CaptureWorker calls the provider after this has committed. */
	@Transactional
	public Hold capture(UUID id) {
		Hold hold = lock(id);
		return switch (hold.status()) {
			case AUTHORIZED -> move(notOverdue(hold), Status.CAPTURE_PENDING);
			case CAPTURE_PENDING, CAPTURE_UNKNOWN, CAPTURED -> hold;
			default -> throw alreadyIn(hold.status());
		};
	}

	@Transactional
	public Hold voidHold(UUID id) {
		Hold hold = lock(id);
		return switch (hold.status()) {
			case AUTHORIZED -> move(notOverdue(hold), Status.VOIDED);
			case VOIDED -> hold;
			default -> throw alreadyIn(hold.status());
		};
	}

	/** Undoes a hold from any state. Calling it again is safe, and retries a reversal that failed. */
	@Transactional
	public Hold undo(UUID id) {
		Hold hold = lock(id);
		return switch (hold.status()) {
			case AUTHORIZED, CAPTURE_PENDING -> move(hold, Status.VOIDED);
			case CAPTURED, REVERSAL_FAILED -> move(hold, Status.REVERSAL_PENDING);
			case CAPTURE_UNKNOWN -> {
				// We cannot reverse what may not have happened, so finish() does it once we know.
				jdbc.sql("update hold set undo_requested = true where id = ?").param(id).update();
				yield hold(id);
			}
			default -> hold;
		};
	}

	@Transactional
	public void expire(UUID id) {
		Hold hold = lock(id);
		if (hold.status() == Status.AUTHORIZED) {
			move(hold, Status.EXPIRED);
		}
	}

	/**
	 * Marks a queued hold UNKNOWN before the provider is called. If we crash during the call the stored
	 * status is already true, and a repeated Kafka message finds nothing to start.
	 */
	@Transactional
	public Optional<Hold> start(UUID id) {
		Hold hold = lock(id);
		return switch (hold.status()) {
			case CAPTURE_PENDING -> Optional.of(move(hold, Status.CAPTURE_UNKNOWN));
			case REVERSAL_PENDING -> Optional.of(move(hold, Status.REVERSAL_UNKNOWN));
			default -> Optional.empty();
		};
	}

	/** Records what the provider did. Does nothing if someone else already settled the hold. */
	@Transactional
	public void finish(UUID id, boolean done) {
		Hold hold = lock(id);
		if (hold.status() == Status.CAPTURE_UNKNOWN) {
			Hold settled = move(hold, done ? Status.CAPTURED : Status.FAILED);
			if (done && hold.undoRequested()) {
				move(settled, Status.REVERSAL_PENDING);
			}
		}
		else if (hold.status() == Status.REVERSAL_UNKNOWN) {
			move(hold, done ? Status.REVERSED : Status.REVERSAL_FAILED);
		}
	}

	List<UUID> overdueHolds() {
		return jdbc.sql("select id from hold where status = 'AUTHORIZED' and expires_at <= now() "
				+ "order by expires_at limit 500")
			.query(UUID.class)
			.list();
	}

	private Hold move(Hold hold, Status to) {
		Hold moved = jdbc.sql("update hold set status = ?, updated_at = now() where id = ? returning *")
			.params(to.name(), hold.id())
			.query(Hold.class)
			.single();
		String from = hold.status().account;
		if (!from.equals(to.account)) {
			// The column names come from the Status enum, never from a request.
			jdbc.sql("update budget set %1$s = %1$s - :amount, %2$s = %2$s + :amount where id = :id"
				.formatted(from.toLowerCase(), to.account.toLowerCase()))
				.param("amount", hold.amount())
				.param("id", hold.budgetId())
				.update();
			record(hold.budgetId(), hold.id(), from, to.account, hold.amount());
		}
		if (to == Status.CAPTURE_PENDING || to == Status.REVERSAL_PENDING) {
			jdbc.sql("insert into outbox (hold_id) values (?)").param(hold.id()).update();
		}
		return moved;
	}

	private Hold lock(UUID id) {
		return find("select * from hold where id = ? for update", id);
	}

	private Hold find(String sql, UUID id) {
		return jdbc.sql(sql)
			.param(id)
			.query(Hold.class)
			.optional()
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Hold not found"));
	}

	private static Hold notOverdue(Hold hold) {
		if (hold.expiresAt().isBefore(OffsetDateTime.now())) {
			throw alreadyIn(Status.EXPIRED);
		}
		return hold;
	}

	private static ResponseStatusException alreadyIn(Status status) {
		return new ResponseStatusException(HttpStatus.CONFLICT, "Hold is already " + status);
	}

	private Hold replay(String idempotencyKey, HoldRequest request) {
		Hold hold = jdbc.sql("select * from hold where budget_id = ? and idempotency_key = ?")
			.params(request.budgetId(), idempotencyKey)
			.query(Hold.class)
			.single();
		if (!hold.request().equals(request)) {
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
