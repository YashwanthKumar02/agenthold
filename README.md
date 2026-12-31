# AgentHold

Card-style authorization for AI agents. Before an agent does something that costs money, it asks for a
**hold**. The hold reserves budget, and is later **captured** (spent), **voided** (released) or **expires**.

Status: phase 1. Capture only moves money in AgentHold's own ledger; nothing calls a real provider yet.

## Run

Needs JDK 25 and Docker. Set `JAVA_HOME`, then:

    ./mvnw spring-boot:run     # starts Postgres through compose.yaml
    ./mvnw verify              # tests, on a throwaway Postgres

| Call | Does |
|---|---|
| `POST /budgets` `{name, currency, amount}` | create a funded budget |
| `GET /budgets/{id}` | available, held and spent |
| `POST /holds` `{budgetId, agentId, action, target, amount}` with an `Idempotency-Key` header | reserve budget |
| `GET /holds/{id}` | hold status |
| `POST /holds/{id}/capture` and `/void` | settle the hold |

Amounts are whole minor units (paise, cents).

## States

    AUTHORIZED -> CAPTURED | VOIDED | EXPIRED (after 15 minutes)

## Design decisions

- **No overspending.** Checking and reserving budget is one conditional `UPDATE`, so Postgres's row lock
  orders competing agents. A `CHECK (available >= 0)` backs it up. The cost: one budget is one hot row.
- **Idempotency.** A unique `(budget_id, idempotency_key)` makes retries return the first hold. Reusing a key
  for a different request gives 422. A declined request is not stored, so its key can be retried.
- **Settle once.** Leaving `AUTHORIZED` is a conditional `UPDATE` too, so a racing capture, void and expiry
  have one winner.
- **Double-entry ledger.** Each row names a debit and a credit account. Balances on `budget` are a running
  total; the tests rebuild them from the ledger and compare.
- **Capture takes no details.** The agent cannot change the action or amount after approval.
- **No authentication yet**, so the server only listens on localhost.

## Next

Phase 2: Kafka outbox, a flaky fake provider, compensation, reconciliation.
Phase 3: MCP endpoint, OAuth2, tracing, approval screen.
