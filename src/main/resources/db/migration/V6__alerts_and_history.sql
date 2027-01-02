-- Why the agent wants this, in its own words.
alter table hold add column reason text;
create index hold_by_target on hold (tenant_id, target, created_at);

-- Alerts still to be sent, written in the same transaction as the hold they are about.
create table alert (
    id          bigint generated always as identity primary key,
    hold_id     uuid        not null references hold,
    channel     text        not null check (channel in ('SLACK', 'EMAIL')),
    attempts    int         not null default 0,
    next_try_at timestamptz not null default now()
);

-- What happened, and who did it. Each budget's entries form a chain: an entry's code covers its contents and the
-- code before it, so changing, removing or reordering entries breaks the chain.
create table history (
    id         bigint generated always as identity primary key,
    tenant_id  text        not null,
    budget_id  uuid        not null references budget,
    seq        bigint      not null,
    created_at timestamptz not null,
    actor      text, -- null is AgentHold itself
    event      text        not null,
    hold_id    uuid references hold,
    agent_id   text,
    action     text,
    target     text,
    amount     bigint,
    detail     text,
    code       text        not null,
    unique (budget_id, seq)
);
create index history_by_tenant on history (tenant_id, id);

-- The end of each budget's chain.
alter table budget
    add column history_seq  bigint not null default 0,
    add column history_code text   not null default '';
