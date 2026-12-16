create table studio_commerce_logo (
    id uuid primary key,
    account_id uuid not null references studio_account(id) on delete cascade,
    bytes bytea not null check (octet_length(bytes) between 1 and 5242880),
    expires_at timestamptz not null default (statement_timestamp() + interval '24 hours')
);

create index studio_commerce_logo_account_idx on studio_commerce_logo (account_id);
create index studio_commerce_logo_expiry_idx on studio_commerce_logo (expires_at);

create table studio_task_commerce_logo (
    task_id uuid primary key references studio_generation_task(id) on delete cascade,
    bytes bytea not null check (octet_length(bytes) between 1 and 5242880)
);
