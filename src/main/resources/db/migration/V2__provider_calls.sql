alter table hold
    add column task_id        text,
    add column undo_requested boolean     not null default false,
    add column created_at     timestamptz not null default now(),
    add column updated_at     timestamptz not null default now(),
    drop constraint hold_status_check,
    add constraint hold_status_check check (status in (
        'AUTHORIZED', 'VOIDED', 'EXPIRED',
        'CAPTURE_PENDING', 'CAPTURE_UNKNOWN', 'CAPTURED', 'FAILED',
        'REVERSAL_PENDING', 'REVERSAL_UNKNOWN', 'REVERSED', 'REVERSAL_FAILED'));

create index hold_by_task on hold (task_id) where task_id is not null;
create index hold_by_update on hold (updated_at);

-- Undoing a captured action moves money back out of SPENT.
alter table ledger_entry
    drop constraint ledger_entry_debit_account_check,
    add constraint ledger_entry_debit_account_check
        check (debit_account in ('FUNDING', 'AVAILABLE', 'HELD', 'SPENT'));

-- Holds waiting to be announced on Kafka, written in the same transaction as the status change.
create table outbox (
    id      bigint generated always as identity primary key,
    hold_id uuid not null references hold
);

-- Differences between our books and the provider's, for a person to look at.
create table mismatch (
    hold_id  uuid        not null references hold,
    detail   text        not null,
    found_at timestamptz not null default now(),
    primary key (hold_id, detail)
);
