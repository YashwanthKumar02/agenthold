-- When a captured hold goes to the provider. Until then it can still be stopped. Null means at once.
alter table hold add column run_at timestamptz;
