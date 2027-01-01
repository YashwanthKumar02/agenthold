-- Rows from before tenants existed belong to 'default'. New rows must always name their tenant.
alter table budget
    add column tenant_id      text   not null default 'default',
    -- Holds above this amount wait for a person. Existing budgets keep working without approval.
    add column approval_above bigint not null default 9223372036854775807 check (approval_above >= 0);
alter table budget
    alter column tenant_id drop default,
    alter column approval_above drop default;
create index budget_by_tenant on budget (tenant_id);

alter table hold
    add column tenant_id   text not null default 'default',
    add column decided_by  text,
    add column decided_at  timestamptz,
    drop constraint hold_status_check,
    add constraint hold_status_check check (status in (
        'AWAITING_APPROVAL', 'DENIED',
        'AUTHORIZED', 'VOIDED', 'EXPIRED',
        'CAPTURE_PENDING', 'CAPTURE_UNKNOWN', 'CAPTURED', 'FAILED',
        'REVERSAL_PENDING', 'REVERSAL_UNKNOWN', 'REVERSED', 'REVERSAL_FAILED'));
alter table hold
    alter column tenant_id drop default,
    alter column expires_at drop default;

drop index hold_open_by_expiry;
create index hold_open_by_expiry on hold (expires_at) where status in ('AWAITING_APPROVAL', 'AUTHORIZED');
drop index hold_by_task;
create index hold_by_task on hold (tenant_id, task_id) where task_id is not null;
create index hold_awaiting_approval on hold (tenant_id, created_at) where status = 'AWAITING_APPROVAL';

-- W3C trace context of the request that queued the work, so one trace covers the whole hold.
alter table outbox add column traceparent text;
