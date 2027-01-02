# AgentHold

Card-style authorization for AI agents. Before an agent does something that costs money, it asks for a
**hold**. The hold reserves budget, and is later **captured** (the action runs), **voided** or **expires**.
A captured action can be **undone**, and every hold is checked against the provider's own records.

## Try it

Needs only Docker, with about 2 GB of free memory:

    git clone https://github.com/YashwanthKumar02/agenthold.git && cd agenthold
    docker compose -f demo.yaml up --build

The first build downloads everything and takes a few minutes. A scripted agent then refunds a small order by itself,
and asks a person about a large one. Open http://localhost:8080, sign in as `asha` / `dev-only` and decide. The
payment provider is a fake, so no money moves.

## Develop

Needs JDK 25, Node and Docker. Set `JAVA_HOME`, then:

    cd ui && npm ci && npm run build && cd ..            # the approval page
    java src/test/java/dev/agenthold/FakeProvider.java   # fake payment provider on port 9090
    ./mvnw spring-boot:run                               # starts Postgres, Keycloak and Jaeger
    ./mvnw verify                                        # tests, on throwaway containers

Then open:

- http://localhost:8080 to create a budget and approve holds. Sign in as `asha` / `dev-only` (tenant acme) or
  `gita` / `dev-only` (tenant globex).
- http://localhost:16686 for traces, and http://localhost:8081/actuator/prometheus for metrics.

To run on Kafka, set `AGENTHOLD_QUEUE=kafka` and `SPRING_DOCKER_COMPOSE_PROFILES_ACTIVE=kafka` first.

Get an agent token (`globex-agent` / `dev-only-globex-secret` is an agent in the other tenant):

    curl http://localhost:8180/realms/agenthold/protocol/openid-connect/token \
      -d grant_type=client_credentials -d client_id=support-agent -d client_secret=dev-only-agent-secret

## Who can do what

The tenant, name and roles come only from the verified token, never from the request.

| Role | Can |
|---|---|
| `agent` | request, capture, void and undo **its own** holds |
| `approver` | approve, deny or undo any hold in the tenant, and see mismatches |
| `admin` | create budgets |

Nobody can decide on their own request. Anything in another tenant answers 404.

## API

Agents can use MCP at `/mcp` (stateless HTTP) with the tools `list_budgets`, `request_hold`, `get_hold`,
`capture_hold`, `undo_hold` and `undo_task`, or REST:

| Call | Does |
|---|---|
| `POST /api/budgets` `{name, currency, amount, approvalAbove}` | create a funded budget |
| `GET /api/budgets`, `GET /api/budgets/{id}` | available, held and spent |
| `POST /api/holds` `{budgetId, taskId?, action, target, amount}` with an `Idempotency-Key` header | reserve budget |
| `GET /api/holds/{id}`, `GET /api/holds?status=` | hold status |
| `POST /api/holds/{id}/approve` and `/deny` | decide on a hold above `approvalAbove` |
| `POST /api/holds/{id}/capture` | queue the action; poll the hold for the result |
| `POST /api/holds/{id}/void` | release a hold that was not captured |
| `POST /api/holds/{id}/undo` | void or reverse, whichever the hold needs |
| `POST /api/tasks/{taskId}/undo` | undo every hold in a task, newest first |
| `GET /api/mismatches` | where the provider's records disagree with ours |

Amounts are whole minor units (paise, cents).

## How a capture works

    POST capture -> Postgres (status + outbox row) -> queue -> worker -> provider
                                                                reconciler -^

    AWAITING_APPROVAL -> AUTHORIZED | DENIED | VOIDED | EXPIRED (after 1 day)
    AUTHORIZED -> VOIDED | EXPIRED (after 15 minutes)
    AUTHORIZED -> CAPTURE_PENDING -> CAPTURE_UNKNOWN -> CAPTURED | FAILED
    CAPTURED -> REVERSAL_PENDING -> REVERSAL_UNKNOWN -> REVERSED | REVERSAL_FAILED

## Break it

The fake provider has no idempotency: calling it twice pays twice. `POST localhost:9090/fault/{name}` changes
how it behaves until the next change: `NONE`, `REFUSE`, `SLOW_DONE` (does it, answers too late), `SLOW_LOST`
(does nothing, answers too late), `DUPLICATE`, `LIE` (says yes, does nothing).

Try `SLOW_DONE`, capture a hold, and kill the app while its status is `CAPTURE_UNKNOWN`. After a restart the
hold becomes `CAPTURED`, and `GET localhost:9090/transactions` still shows one payment.

## Refund on Stripe

AgentHold can refund Stripe payments in test mode. It refuses live keys for now. Set these, then start it as usual:

| Variable | Value |
|---|---|
| `AGENTHOLD_PROVIDER` | `stripe` |
| `STRIPE_API_KEY` | a test key that can read PaymentIntents and write Refunds |
| `STRIPE_TENANT` | the one tenant that may use this Stripe account |
| `STRIPE_WEBHOOK_SECRET` | optional, to settle results sooner. Send `refund.*` events to `/webhooks/stripe` |

A hold's action is then `refund`, its target a PaymentIntent such as `pi_123`, and the budget must be in the
payment's currency. `STRIPE_API_KEY=... ./mvnw test -Dtest=StripeLiveTests` checks the connection against the real
Stripe. The other tests use a stand-in written from Stripe's documentation.

To add another provider, implement `Connector`.

## Design decisions

- **The provider timed out. Did it happen?** The hold is marked `UNKNOWN` *before* the call, so a timeout or a
  crash leaves a status that is already true. Nothing retries it. The reconciler asks the provider, and only
  after 2 minutes without a transaction does it decide that nothing happened.
- **Retrying a Stripe refund is safe, for a day.** The hold's id is Stripe's `Idempotency-Key` and is also stored on
  the refund. If Stripe has no record of the refund after 2 minutes, it is sent again with the same key. Stripe may
  forget keys after 24 hours, so after 23 AgentHold only looks and never sends.
- **A refund can fail after it succeeded.** Stripe may report this later. The money then goes back to the budget.
- **Stripe's messages are only hints.** A signed message makes AgentHold ask Stripe for the current state, so late,
  repeated or reordered messages do no harm.
- **Transactional outbox.** The status and the outbox row commit together, so a capture is never lost. Work can
  arrive twice; only the first finds the hold `PENDING`.
- **Kafka is optional.** By default the outbox table is the queue, so Postgres is all you run. Kafka spreads the
  work over more instances. The same tests run on both.
- **No dead-letter topic.** A message is just a hold id and Postgres has the truth. If one is lost, the
  reconciler queues the hold again, which is safe because `PENDING` means the provider was not called.
- **Circuit breaker.** When half of the last 100 calls gave no clear answer, the worker stops calling the
  provider for a minute. Those holds stay `PENDING`, because we know they did not run, and are queued again.
- **Two ways in.** Agents send a bearer token with every request. People get a session cookie with CSRF
  protection, and their tokens never reach the browser.
- **One trace per hold.** The outbox row stores the trace id, so a trace runs from the agent's request through
  the queue to the provider call.
- **Undo is honest.** Stripe's API cannot take a card refund back, so a refund waits 60 seconds after capture
  (`AGENTHOLD_UNDO_WINDOW`) before it is sent, and can be stopped until then. After that, undo answers 409 instead of
  pretending. Actions a provider can reverse run at once.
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

## Deploy

`docker build -t agenthold .` gives an image that runs as a non-root user and logs JSON. Set:

| Variable | Value |
|---|---|
| `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` | Postgres |
| `AGENTHOLD_QUEUE` | `postgres` (the default) or `kafka` |
| `SPRING_KAFKA_BOOTSTRAP_SERVERS` | Kafka, if you use it. Create the `hold-work` topic yourself to choose its replication |
| `AGENTHOLD_ISSUER` | the OpenID Connect issuer URL |
| `SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_IDP_CLIENT_ID`, `..._CLIENT_SECRET` | the login client |
| `AGENTHOLD_UNDO_WINDOW` | how long an action that cannot be reversed waits, `60s` by default |
| `PROVIDER_URL` | the payment provider, unless you use Stripe |
| `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT` | trace collector |

Tokens need the audience `agenthold`, a `tenant` claim, a `roles` list and `preferred_username`. Users must not
be able to edit their own tenant. `keycloak/agenthold-realm.json` shows the setup, but it is for development
only: its passwords are public.

- Put it behind a proxy that ends TLS and **overwrites** the `X-Forwarded-*` headers, which the app trusts.
- Keep port 8081 private. It serves metrics and `/actuator/health/liveness` and `/readiness`.
- Alert on `agenthold_holds_unknown`, `agenthold_outbox_waiting` and `agenthold_mismatches`.
- With several instances, use sticky sessions: sessions are kept in memory. Everything else can run in parallel.

## Known limits

- Stripe refunds work in test mode only, with one Stripe account for the whole server.
- If Stripe reports a late failure more than a day after the refund and its message is lost, nobody is told.
- A provider that runs an action more than 2 minutes late is reported as a mismatch, not prevented.
- The audit covers holds changed in the last day and ignores provider transactions it has no hold for.
- No rate limiting: do that in the proxy.
- Any agent can spend from any budget in its tenant, and budgets cannot be topped up or closed yet.

## Branches and releases

Branch from `develop` and open pull requests into it. The tests must pass before merging. Releases go from
`develop` to a `release-x.x.x` branch, then to `main`, where they are tagged. [CHANGELOG.md](CHANGELOG.md) lists
what changed.

## Licence

[Apache 2.0](LICENSE)
