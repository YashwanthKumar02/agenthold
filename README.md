# AgentHold

Card-style authorization for AI agents. Before an agent does something that costs money, it asks for a
**hold**. The hold reserves budget, and is later **captured** (the action runs), **voided** or **expires**.
A captured action can be **undone**, and every hold is checked against the provider's own records.

## Run

Needs JDK 25 and Docker. Set `JAVA_HOME`, then:

    java src/test/java/dev/agenthold/FakeProvider.java   # fake payment provider on port 9090
    ./mvnw spring-boot:run                               # starts Postgres and Kafka through compose.yaml
    ./mvnw verify                                        # tests, on throwaway containers

| Call | Does |
|---|---|
| `POST /budgets` `{name, currency, amount}` | create a funded budget |
| `GET /budgets/{id}` | available, held and spent |
| `POST /holds` `{budgetId, taskId?, agentId, action, target, amount}` with an `Idempotency-Key` header | reserve budget |
| `GET /holds/{id}` | hold status |
| `POST /holds/{id}/capture` | queue the action; poll the hold for the result |
| `POST /holds/{id}/void` | release a hold that was not captured |
| `POST /holds/{id}/undo` | void or reverse, whichever the hold needs |
| `POST /tasks/{taskId}/undo` | undo every hold in a task, newest first |
| `GET /mismatches` | where the provider's records disagree with ours |

Amounts are whole minor units (paise, cents).

## How a capture works

    POST capture -> Postgres (status + outbox row) -> relay -> Kafka -> worker -> provider
                                                                          reconciler -^

    AUTHORIZED -> VOIDED | EXPIRED (after 15 minutes)
    AUTHORIZED -> CAPTURE_PENDING -> CAPTURE_UNKNOWN -> CAPTURED | FAILED
    CAPTURED -> REVERSAL_PENDING -> REVERSAL_UNKNOWN -> REVERSED | REVERSAL_FAILED

## Break it

The fake provider has no idempotency: calling it twice pays twice. `POST localhost:9090/fault/{name}` changes
how it behaves until the next change: `NONE`, `REFUSE`, `SLOW_DONE` (does it, answers too late), `SLOW_LOST`
(does nothing, answers too late), `DUPLICATE`, `LIE` (says yes, does nothing).

Try `SLOW_DONE`, capture a hold, and kill the app while its status is `CAPTURE_UNKNOWN`. After a restart the
hold becomes `CAPTURED`, and `GET localhost:9090/transactions` still shows one payment.

## Design decisions

- **The provider timed out. Did it happen?** The hold is marked `UNKNOWN` *before* the call, so a timeout or a
  crash leaves a status that is already true. Nothing retries it. The reconciler asks the provider, and only
  after 2 minutes without a transaction does it decide that nothing happened.
- **Transactional outbox.** The status and the outbox row commit together, so a capture is never lost between
  Postgres and Kafka. Messages can arrive twice; only the first finds the hold `PENDING`.
- **No dead-letter topic.** A message is just a hold id and Postgres has the truth. If one is lost, the
  reconciler queues the hold again, which is safe because `PENDING` means the provider was not called.
- **Undoing a task is a saga.** Each hold is its own transaction, and calling undo again finishes a partial
  one. If an action's result is unknown, the undo waits until it is known.
- **The audit reports, it does not repair.** A duplicate or missing payment needs a person.
- **No overspending.** Checking and reserving budget is one conditional `UPDATE`, so Postgres's row lock
  orders competing agents. A `CHECK (available >= 0)` backs it up. The cost: one budget is one hot row.
- **Idempotency.** A unique `(budget_id, idempotency_key)` makes retries return the first hold. Reusing a key
  for a different request gives 422. A declined request is not stored, so its key can be retried.
- **Settle once.** Every status change locks the hold row first, so racing calls take turns.
- **Double-entry ledger.** Each row names a debit and a credit account. Balances on `budget` are a running
  total; the tests rebuild them from the ledger and compare.
- **Capture takes no details.** The agent cannot change the action or amount after approval.

## Known limits

- No authentication yet, so the server only listens on localhost.
- A provider that runs an action more than 2 minutes late is reported as a mismatch, not prevented.
- The audit covers holds changed in the last day and ignores provider transactions it has no hold for.
- No circuit breaker: while the provider is down, captures wait in `UNKNOWN` with their money held.

## Next

Phase 3: MCP endpoint, OAuth2, tracing, approval screen.
