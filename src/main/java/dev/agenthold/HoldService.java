package dev.agenthold;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.agenthold.Hold.Status;
import io.micrometer.tracing.Tracer;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.server.ResponseStatusException;

/**
 * Every method locks the hold row before the budget row, so concurrent calls cannot deadlock. Methods that
 * take a Caller are for requests and check access. The others are only for the background jobs.
 */
@Service
@Validated
public class HoldService {

	private final JdbcClient jdbc;

	private final Tracer tracer;

	private final Connector connector;

	private final RuleService rules;

	private final History history;

	private final Alerts alerts;

	private final Duration undoWindow;

	HoldService(JdbcClient jdbc, Tracer tracer, Connector connector, RuleService rules, History history,
			Alerts alerts, @Value("${agenthold.undo-window}") Duration undoWindow) {
		this.jdbc = jdbc;
		this.tracer = tracer;
		this.connector = connector;
		this.rules = rules;
		this.history = history;
		this.alerts = alerts;
		this.undoWindow = undoWindow;
	}

	@Transactional
	public Budget createBudget(Caller caller, String name, String currency, long amount, long approvalAbove,
			List<Rule> allowed) {
		UUID id = jdbc.sql("insert into budget (tenant_id, name, currency, available, approval_above) "
				+ "values (?, ?, ?, ?, ?) returning id")
			.params(caller.tenantId(), name, currency, amount, approvalAbove)
			.query(UUID.class)
			.single();
		record(id, null, "FUNDING", "AVAILABLE", amount);
		history.add(id, caller.name(), "BUDGET_CREATED", null, amount, "%s, approval above %s".formatted(name,
				Money.text(approvalAbove, currency)));
		rules.replace(caller, id, allowed);
		return findBudget(caller.tenantId(), id);
	}

	@Transactional
	public Budget topUp(Caller caller, UUID id, @NotBlank @Size(max = 200) String idempotencyKey, long amount) {
		// Locked first, so a retry sent at the same moment waits here and then finds the entry.
		Budget budget = jdbc.sql("select * from budget where id = ? and tenant_id = ? for no key update")
			.params(id, caller.tenantId())
			.query(Budget.class)
			.optional()
			.orElseThrow(HoldService::noBudget);
		var earlier = jdbc.sql("select amount from ledger_entry where budget_id = ? and idempotency_key = ?")
			.params(id, idempotencyKey)
			.query(Long.class)
			.optional();
		if (earlier.isPresent()) {
			if (earlier.get() != amount) {
				throw keyReused();
			}
			return budget;
		}
		if (budget.closed()) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "Budget is closed");
		}
		jdbc.sql("update budget set available = available + ? where id = ?").params(amount, id).update();
		jdbc.sql("insert into ledger_entry (budget_id, debit_account, credit_account, amount, idempotency_key) "
				+ "values (?, 'FUNDING', 'AVAILABLE', ?, ?)")
			.params(id, amount, idempotencyKey)
			.update();
		history.add(id, caller.name(), "TOPPED_UP", null, amount, null);
		return findBudget(caller.tenantId(), id);
	}

	/** Stops new requests. Holds that already exist can still finish. */
	@Transactional
	public Budget closeBudget(Caller caller, UUID id) {
		int closed = jdbc.sql("update budget set closed = true where id = ? and tenant_id = ? and not closed")
			.params(id, caller.tenantId())
			.update();
		if (closed == 1) {
			history.add(id, caller.name(), "BUDGET_CLOSED", null, null, null);
		}
		return findBudget(caller.tenantId(), id);
	}

	/** An agent sees only the open budgets that a rule lets it use. */
	public List<Budget> budgets(Caller caller) {
		return jdbc.sql("""
				select * from budget b where tenant_id = :tenant and (:all or not closed and exists (
				    select 1 from budget_rule where budget_id = b.id and (agent is null or agent = :name)))
				order by closed, name limit 200""")
			.param("tenant", caller.tenantId())
			.param("all", caller.seesWholeTenant())
			.param("name", caller.name())
			.query(Budget.class)
			.list();
	}

	/** Without the limit that keeps the page fast. */
	List<Budget> allBudgets(Caller caller) {
		return jdbc.sql("select * from budget where tenant_id = ?")
			.param(caller.tenantId())
			.query(Budget.class)
			.list();
	}

	public Budget budget(Caller caller, UUID id) {
		Budget budget = findBudget(caller.tenantId(), id);
		if (!caller.seesWholeTenant()
				&& rules.rules(id).stream().noneMatch(r -> r.agent() == null || r.agent().equals(caller.name()))) {
			throw noBudget();
		}
		return budget;
	}

	private Budget findBudget(String tenantId, UUID id) {
		return jdbc.sql("select * from budget where id = ? and tenant_id = ?")
			.params(id, tenantId)
			.query(Budget.class)
			.optional()
			.orElseThrow(HoldService::noBudget);
	}

	private static ResponseStatusException noBudget() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND, "Budget not found");
	}

	private static ResponseStatusException keyReused() {
		return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
				"Idempotency-Key was already used for a different request");
	}

	public Hold hold(Caller caller, UUID id) {
		return visible(caller, find("select * from hold where id = ?", id));
	}

	/** Oldest first, so nothing waits forever at the bottom of the approval list. */
	public List<Hold> holds(Caller caller, Status status) {
		return jdbc.sql("""
				select * from hold where tenant_id = :tenant and status = :status and (:all or agent_id = :name)
				order by created_at limit 200""")
			.param("tenant", caller.tenantId())
			.param("status", status.name())
			.param("all", caller.seesWholeTenant())
			.param("name", caller.name())
			.query(Hold.class)
			.list();
	}

	/** What already happened, or may still happen, to the same payment or order. */
	List<Hold> earlier(Hold hold) {
		return jdbc.sql("""
				select * from hold where tenant_id = :tenant and target = :target and id <> :id
				and created_at <= :created and status not in (:released) order by created_at desc limit 20""")
			.param("tenant", hold.tenantId())
			.param("target", hold.target())
			.param("id", hold.id())
			.param("created", hold.createdAt())
			.param("released", Status.RELEASED.stream().map(Status::name).toList())
			.query(Hold.class)
			.list();
	}

	/** Newest first, because a task is undone in the opposite order to how it was done. */
	public List<UUID> taskHolds(Caller caller, String taskId) {
		List<UUID> ids = jdbc.sql("""
				select id from hold where tenant_id = :tenant and task_id = :task and (:all or agent_id = :name)
				order by created_at desc""")
			.param("tenant", caller.tenantId())
			.param("task", taskId)
			.param("all", caller.seesWholeTenant())
			.param("name", caller.name())
			.query(UUID.class)
			.list();
		if (ids.isEmpty()) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Task not found");
		}
		return ids;
	}

	@Transactional
	public Hold authorize(Caller caller, @NotBlank @Size(max = 200) String idempotencyKey,
			@Valid HoldRequest request) {
		Budget budget = budget(caller, request.budgetId());
		boolean needsApproval = request.amount() > budget.approvalAbove();
		// A concurrent request with the same key waits here until the first one commits or rolls back.
		var inserted = jdbc.sql("""
				insert into hold (tenant_id, budget_id, idempotency_key, task_id, agent_id, action, target, amount,
				                  reason, status, expires_at)
				values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now() + cast(? as interval))
				on conflict (budget_id, idempotency_key) do nothing
				returning *""")
			.params(caller.tenantId(), request.budgetId(), idempotencyKey, request.taskId(), caller.name(),
					request.action(), request.target(), request.amount(), request.reason(),
					(needsApproval ? Status.AWAITING_APPROVAL : Status.AUTHORIZED).name(),
					needsApproval ? "1 day" : "15 minutes")
			.query(Hold.class)
			.optional();
		if (inserted.isEmpty()) {
			return replay(caller, idempotencyKey, request);
		}

		// Check and reserve in one statement: a separate read would let two agents spend the same money.
		int reserved = jdbc
			.sql("update budget set available = available - :amount, held = held + :amount "
					+ "where id = :id and available >= :amount and not closed")
			.param("amount", request.amount())
			.param("id", request.budgetId())
			.update();
		if (reserved == 0) {
			// Rolls back the hold too, so the same key can be retried once budget frees up.
			throw new ResponseStatusException(HttpStatus.CONFLICT,
					findBudget(caller.tenantId(), request.budgetId()).closed() ? "Budget is closed"
							: "Insufficient budget");
		}
		// After the update above, because it locks the budget and so makes other requests wait.
		rules.refusal(inserted.get()).ifPresent(refusal -> {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN, refusal.message());
		});
		record(request.budgetId(), inserted.get().id(), "AVAILABLE", "HELD", request.amount());
		// ALLOWED means that nobody had to approve it.
		history.add(request.budgetId(), caller.name(), needsApproval ? "REQUESTED" : "ALLOWED", inserted.get(),
				request.amount(), request.reason());
		if (needsApproval) {
			alerts.queue(inserted.get());
		}
		return inserted.get();
	}

	@Transactional
	public Hold approve(Caller caller, UUID id) {
		return decide(caller, id, Status.AUTHORIZED);
	}

	@Transactional
	public Hold deny(Caller caller, UUID id) {
		return decide(caller, id, Status.DENIED);
	}

	/**
	 * Queues the action. CaptureWorker calls the provider after this has committed, and after the undo window if
	 * the action cannot be taken back.
	 */
	@Transactional
	public Hold capture(Caller caller, UUID id) {
		Hold hold = visible(caller, lock(id));
		return switch (hold.status()) {
			case AUTHORIZED -> {
				jdbc.sql("update hold set run_at = now() + cast(? as interval) where id = ?")
					.params(connector.reversible() ? "0" : undoWindow.toString(), notOverdue(hold).id())
					.update();
				yield move(caller.name(), hold, Status.CAPTURE_PENDING);
			}
			case CAPTURE_PENDING, CAPTURE_UNKNOWN, CAPTURED -> hold;
			default -> throw alreadyIn(hold.status());
		};
	}

	@Transactional
	public Hold voidHold(Caller caller, UUID id) {
		Hold hold = visible(caller, lock(id));
		return switch (hold.status()) {
			case AUTHORIZED, AWAITING_APPROVAL -> move(caller.name(), notOverdue(hold), Status.VOIDED);
			case VOIDED -> hold;
			default -> throw alreadyIn(hold.status());
		};
	}

	/**
	 * Undoes a hold from any state, unless it is finished and cannot be taken back. Calling it again is safe, and
	 * retries a reversal that failed.
	 */
	@Transactional
	public Hold undo(Caller caller, UUID id) {
		Hold hold = visible(caller, lock(id));
		return switch (hold.status()) {
			case AWAITING_APPROVAL, AUTHORIZED, CAPTURE_PENDING -> move(caller.name(), hold, Status.VOIDED);
			case CAPTURED, REVERSAL_FAILED -> {
				if (!connector.reversible()) {
					throw new ResponseStatusException(HttpStatus.CONFLICT, "This is finished and cannot be taken back");
				}
				yield move(caller.name(), hold, Status.REVERSAL_PENDING);
			}
			case CAPTURE_UNKNOWN -> {
				// We cannot reverse what may not have happened, so finish() does it once we know.
				if (!hold.undoRequested()) {
					jdbc.sql("update hold set undo_requested = true where id = ?").param(id).update();
					history.add(hold.budgetId(), caller.name(), "UNDO_REQUESTED", hold, hold.amount(), null);
				}
				yield lock(id);
			}
			default -> hold;
		};
	}

	@Transactional
	public void expire(UUID id) {
		Hold hold = lock(id);
		// Check the time again: the hold may have been approved, and given more time, since it was listed.
		if ((hold.status() == Status.AUTHORIZED || hold.status() == Status.AWAITING_APPROVAL) && overdue(hold)) {
			move(null, hold, Status.EXPIRED);
		}
	}

	/**
	 * Marks a queued hold UNKNOWN before the provider is called. If we crash during the call the stored
	 * status is already true, and a repeated message finds nothing to start.
	 */
	@Transactional
	public Optional<Hold> start(UUID id) {
		Hold hold = lock(id);
		return switch (hold.status()) {
			case CAPTURE_PENDING -> Optional.of(move(null, hold, Status.CAPTURE_UNKNOWN));
			case REVERSAL_PENDING -> Optional.of(move(null, hold, Status.REVERSAL_UNKNOWN));
			default -> Optional.empty();
		};
	}

	/** Records what the provider did. Does nothing if someone else already settled the hold. */
	@Transactional
	public void finish(UUID id, boolean done) {
		Hold hold = lock(id);
		if (hold.status() == Status.CAPTURE_UNKNOWN) {
			Hold settled = move(null, hold, done ? Status.CAPTURED : Status.FAILED);
			if (done && hold.undoRequested() && connector.reversible()) {
				move(null, settled, Status.REVERSAL_PENDING);
			}
		}
		else if (hold.status() == Status.REVERSAL_UNKNOWN) {
			move(null, hold, done ? Status.REVERSED : Status.REVERSAL_FAILED);
		}
	}

	/** The provider accepted the action, but later said that it failed after all. */
	@Transactional
	public void failLate(UUID id) {
		Hold hold = lock(id);
		if (hold.status() == Status.CAPTURED || hold.status() == Status.REVERSAL_FAILED) {
			move(null, hold, Status.FAILED);
		}
	}

	Optional<Hold> anyHold(UUID id) {
		return jdbc.sql("select * from hold where id = ?").param(id).query(Hold.class).optional();
	}

	/** Names to choose from when writing a rule. */
	List<String> agents(Caller caller) {
		return jdbc.sql("select distinct agent_id from hold where tenant_id = ? order by agent_id limit 200")
			.param(caller.tenantId())
			.query(String.class)
			.list();
	}

	List<UUID> overdueHolds() {
		return jdbc.sql("select id from hold where status in ('AWAITING_APPROVAL', 'AUTHORIZED') and expires_at <= now() "
				+ "order by expires_at limit 500")
			.query(UUID.class)
			.list();
	}

	private Hold decide(Caller caller, UUID id, Status decision) {
		Hold hold = visible(caller, lock(id));
		if (hold.agentId().equals(caller.name())) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You cannot decide on your own request");
		}
		if (hold.status() != Status.AWAITING_APPROVAL) {
			throw alreadyIn(hold.status());
		}
		jdbc.sql("update hold set decided_by = ?, decided_at = now(), expires_at = now() + interval '15 minutes' "
				+ "where id = ?")
			.params(caller.name(), notOverdue(hold).id())
			.update();
		return move(caller.name(), hold, decision);
	}

	/** The actor is null when AgentHold does it by itself. */
	private Hold move(String actor, Hold hold, Status to) {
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
		// UNKNOWN only means that the provider is being called, so it is not something that happened.
		if (to != Status.CAPTURE_UNKNOWN && to != Status.REVERSAL_UNKNOWN) {
			history.add(hold.budgetId(), actor, to == Status.AUTHORIZED ? "APPROVED" : to.name(), hold, hold.amount(),
					null);
		}
		if (to == Status.CAPTURE_PENDING || to == Status.REVERSAL_PENDING) {
			jdbc.sql("insert into outbox (hold_id, traceparent) values (?, ?)")
				.params(hold.id(), traceparent())
				.update();
		}
		return moved;
	}

	private String traceparent() {
		var span = tracer.currentSpan();
		return span == null ? null
				: "00-%s-%s-%s".formatted(span.context().traceId(), span.context().spanId(),
						Boolean.TRUE.equals(span.context().sampled()) ? "01" : "00");
	}

	/** Not found rather than forbidden, so nobody can test which ids exist. */
	private static Hold visible(Caller caller, Hold hold) {
		if (!caller.canSee(hold)) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Hold not found");
		}
		return hold;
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
		if (overdue(hold)) {
			throw alreadyIn(Status.EXPIRED);
		}
		return hold;
	}

	private static boolean overdue(Hold hold) {
		return hold.expiresAt().isBefore(OffsetDateTime.now());
	}

	private static ResponseStatusException alreadyIn(Status status) {
		return new ResponseStatusException(HttpStatus.CONFLICT, "Hold is already " + status);
	}

	private Hold replay(Caller caller, String idempotencyKey, HoldRequest request) {
		Hold hold = jdbc.sql("select * from hold where budget_id = ? and idempotency_key = ?")
			.params(request.budgetId(), idempotencyKey)
			.query(Hold.class)
			.single();
		if (!request.sameAs(hold) || !hold.agentId().equals(caller.name())) {
			throw keyReused();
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
