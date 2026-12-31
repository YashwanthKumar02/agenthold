-- All amounts are in minor units (paise, cents).
create table budget (
    id         uuid primary key default gen_random_uuid(),
    name       text   not null,
    currency   text   not null check (currency ~ '^[A-Z]{3}$'),
    available  bigint not null check (available >= 0),
    held       bigint not null default 0 check (held >= 0),
    spent      bigint not null default 0 check (spent >= 0)
);

create table hold (
    id              uuid primary key default gen_random_uuid(),
    budget_id       uuid        not null references budget,
    idempotency_key text        not null,
    agent_id        text        not null,
    action          text        not null,
    target          text        not null,
    amount          bigint      not null check (amount > 0),
    status          text        not null default 'AUTHORIZED'
                    check (status in ('AUTHORIZED', 'CAPTURED', 'VOIDED', 'EXPIRED')),
    expires_at      timestamptz not null default now() + interval '15 minutes',
    unique (budget_id, idempotency_key)
);

create index hold_open_by_expiry on hold (expires_at) where status = 'AUTHORIZED';

-- One row is a debit and a credit together, so the books cannot go out of balance.
create table ledger_entry (
    id             bigint generated always as identity primary key,
    budget_id      uuid        not null references budget,
    hold_id        uuid        references hold,
    debit_account  text        not null check (debit_account in ('FUNDING', 'AVAILABLE', 'HELD')),
    credit_account text        not null check (credit_account in ('AVAILABLE', 'HELD', 'SPENT')),
    amount         bigint      not null check (amount > 0),
    created_at     timestamptz not null default now(),
    check (debit_account <> credit_account)
);

create index ledger_entry_budget on ledger_entry (budget_id);
