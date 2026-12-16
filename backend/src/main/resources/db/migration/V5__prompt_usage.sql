create table studio_prompt_usage (
    id uuid primary key,
    account_id uuid not null references studio_account(id),
    model_id uuid references studio_model_revision(id),
    points integer not null check (points between 0 and 10000),
    status text not null default 'HELD' check (status in ('HELD', 'SUCCEEDED', 'FAILED')),
    created_at timestamptz not null default clock_timestamp(),
    expires_at timestamptz not null default clock_timestamp() + interval '90 seconds',
    completed_at timestamptz,
    check ((status = 'HELD') = (completed_at is null))
);
create index studio_prompt_usage_expiry on studio_prompt_usage(expires_at) where status = 'HELD';
create index studio_prompt_usage_owner on studio_prompt_usage(account_id, created_at desc);

alter table studio_wallet_ledger add column prompt_usage_id uuid references studio_prompt_usage(id);

do $$
declare rule record;
begin
    for rule in select conname from pg_constraint
        where conrelid = 'studio_wallet_ledger'::regclass and contype = 'c'
            and pg_get_constraintdef(oid) like '%adjustment_id%'
    loop
        execute format('alter table studio_wallet_ledger drop constraint %I', rule.conname);
    end loop;
end;
$$;

alter table studio_wallet_ledger add constraint studio_wallet_ledger_subject check (
    (operation = 'GRANT' and adjustment_id is not null and task_id is null and prompt_usage_id is null)
    or (operation in ('HOLD', 'CAPTURE', 'RELEASE') and adjustment_id is null
        and ((task_id is not null and prompt_usage_id is null)
            or (task_id is null and prompt_usage_id is not null)))
);
create unique index studio_wallet_ledger_prompt_operation on studio_wallet_ledger(prompt_usage_id, operation);
create unique index studio_wallet_ledger_prompt_settlement on studio_wallet_ledger(prompt_usage_id)
    where operation in ('CAPTURE', 'RELEASE');
