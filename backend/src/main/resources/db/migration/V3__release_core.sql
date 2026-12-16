create table studio_wallet (
    account_id uuid primary key references studio_account(id),
    plan text not null default 'BASIC' check (plan in ('BASIC', 'PRO', 'FLAGSHIP')),
    credits bigint not null default 0 check (credits >= 0),
    held bigint not null default 0 check (held between 0 and credits)
);

insert into studio_wallet (account_id) select id from studio_account;

create table studio_catalog_control (
    singleton boolean primary key check (singleton)
);
insert into studio_catalog_control values (true);

create table studio_provider_connection (
    id uuid primary key,
    name text not null,
    alias text not null unique check (alias ~ '^[a-z][a-z0-9-]{0,47}$'),
    vendor text not null default 'VOLCENGINE_ARK' check (vendor = 'VOLCENGINE_ARK'),
    channel text not null default 'OFFICIAL' check (channel = 'OFFICIAL'),
    created_at timestamptz not null default now()
);

create table studio_model_revision (
    id uuid primary key,
    created_by uuid not null references studio_admin_account(id),
    provider_id uuid not null references studio_provider_connection(id),
    provider_model text not null,
    name text not null,
    tier text not null check (tier in ('BASIC', 'PRO', 'FLAGSHIP')),
    type text not null check (type in ('IMAGE', 'VIDEO')),
    mode text not null default 'HIGH_SPEED' check (mode = 'HIGH_SPEED'),
    cost integer not null check (cost between 1 and 10000),
    ratio text not null check (ratio in ('1:1', '16:9', '9:16', '4:3', '3:4')),
    quality text not null,
    duration integer,
    status text not null default 'DRAFT' check (status in ('DRAFT', 'PUBLISHED', 'SUSPENDED')),
    version integer not null default 1 check (version >= 1),
    created_at timestamptz not null default now(),
    check ((type = 'IMAGE' and quality = '2K' and duration is null)
        or (type = 'VIDEO' and quality in ('480P', '720P', '1080P') and duration is not null and duration between 4 and 12))
);
create index studio_model_public on studio_model_revision(type, mode, tier) where status = 'PUBLISHED';

create table studio_model_access_policy (
    id uuid primary key,
    name text not null,
    subject_type text not null check (subject_type in ('USER', 'TASK', 'GROUP')),
    subject_account_id uuid references studio_account(id),
    subject_selector text not null,
    tier text not null check (tier in ('BASIC', 'PRO', 'FLAGSHIP')),
    effect text not null check (effect in ('ALLOW', 'DENY')),
    enabled boolean not null default true,
    created_at timestamptz not null default now(),
    check ((subject_type = 'USER' and subject_account_id is not null and subject_selector = '')
        or (subject_type = 'TASK' and subject_account_id is null and subject_selector in ('IMAGE', 'VIDEO'))
        or (subject_type = 'GROUP' and subject_account_id is null and subject_selector = 'ALL_USERS'))
);
create index studio_policy_active on studio_model_access_policy(tier, effect) where enabled;

create table studio_generation_quote (
    id uuid primary key,
    account_id uuid not null references studio_account(id),
    model_id uuid not null references studio_model_revision(id),
    model_version integer not null,
    prompt text not null,
    params jsonb not null check (jsonb_typeof(params) = 'object'),
    points integer not null check (points > 0),
    created_at timestamptz not null default now(),
    expires_at timestamptz not null,
    unique (id, account_id)
);

create table studio_generation_task (
    id uuid primary key,
    account_id uuid not null references studio_account(id),
    quote_id uuid not null unique,
    idempotency_key text not null,
    status text not null default 'QUEUED' check (status in ('QUEUED', 'RUNNING', 'SUCCEEDED', 'CANCELED', 'FAILED')),
    created_at timestamptz not null default now(),
    available_at timestamptz not null default now(),
    completed_at timestamptz,
    lease_id uuid,
    lease_until timestamptz,
    attempts integer not null default 0 check (attempts >= 0),
    upstream_job_id text,
    error_code text,
    result_urls jsonb not null default '[]'::jsonb check (jsonb_typeof(result_urls) = 'array'),
    unique (account_id, idempotency_key),
    foreign key (quote_id, account_id) references studio_generation_quote(id, account_id),
    check ((status in ('QUEUED', 'RUNNING')) = (completed_at is null)),
    check ((lease_id is null) = (lease_until is null)),
    check (lease_id is null or status = 'RUNNING'),
    check ((status = 'SUCCEEDED') = (jsonb_array_length(result_urls) > 0))
);
create index studio_generation_task_owner on studio_generation_task(account_id, created_at desc);
create index studio_generation_task_history on studio_generation_task(created_at desc);
create index studio_generation_task_claim on studio_generation_task(available_at, created_at) where status in ('QUEUED', 'RUNNING');

create table studio_admin_audit (
    id uuid primary key,
    actor_id uuid not null references studio_admin_account(id),
    action text not null,
    target_id uuid not null,
    target_kind text not null,
    reason text not null,
    details jsonb not null default '{}'::jsonb,
    created_at timestamptz not null default now()
);
create index studio_admin_audit_recent on studio_admin_audit(created_at desc);

create function studio_guard_audit_log() returns trigger language plpgsql as $$
begin
    raise exception 'studio_admin_audit is append-only';
end;
$$;
create trigger studio_admin_audit_immutable before update or delete or truncate on studio_admin_audit
    for each statement execute function studio_guard_audit_log();

create table studio_wallet_adjustment (
    id uuid primary key,
    account_id uuid not null references studio_account(id),
    actor_id uuid not null references studio_admin_account(id),
    idempotency_key uuid not null,
    credits bigint,
    plan text check (plan in ('BASIC', 'PRO', 'FLAGSHIP')),
    reason text not null,
    response jsonb not null,
    created_at timestamptz not null default now(),
    unique (actor_id, idempotency_key),
    check (credits > 0 or (credits is null and plan is not null))
);

create table studio_wallet_ledger (
    id bigint generated always as identity primary key,
    account_id uuid not null references studio_wallet(account_id),
    task_id uuid references studio_generation_task(id),
    adjustment_id uuid unique references studio_wallet_adjustment(id),
    operation text not null check (operation in ('HOLD', 'CAPTURE', 'RELEASE', 'GRANT')),
    amount bigint not null check (amount > 0),
    created_at timestamptz not null default now(),
    unique (task_id, operation),
    check ((operation = 'GRANT' and adjustment_id is not null and task_id is null)
        or (operation <> 'GRANT' and adjustment_id is null and task_id is not null))
);
create unique index studio_wallet_ledger_settlement on studio_wallet_ledger(task_id)
    where operation in ('CAPTURE', 'RELEASE');
