-- Who may spend from a budget, and how much. Null means any agent, any action or no limit.
create table budget_rule (
    id          bigint generated always as identity primary key,
    budget_id   uuid   not null references budget,
    agent       text,
    action      text,
    max_amount  bigint check (max_amount > 0),
    daily_limit bigint check (daily_limit > 0)
);
create index budget_rule_by_budget on budget_rule (budget_id);

-- Until now every agent could use every budget in its tenant. New budgets start with no rules, so with no access.
insert into budget_rule (budget_id) select id from budget;

-- For adding up what an agent spent in the last day.
create index hold_by_agent on hold (budget_id, agent_id, created_at);

alter table budget add column closed boolean not null default false;

-- Lets a top-up be retried without adding the money twice.
alter table ledger_entry add column idempotency_key text;
create unique index ledger_entry_once on ledger_entry (budget_id, idempotency_key);
