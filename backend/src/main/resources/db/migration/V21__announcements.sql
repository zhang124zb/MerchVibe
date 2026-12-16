alter table studio_user_settings
    add column activity_announcement boolean not null default false;

create table studio_announcement (
    id uuid primary key,
    kind text not null check (kind in ('ACTIVITY', 'MAINTENANCE')),
    title text not null check (char_length(title) between 1 and 100),
    body text not null check (char_length(body) between 1 and 2000),
    publish_at timestamptz not null,
    expires_at timestamptz check (expires_at > publish_at),
    maintenance_starts_at timestamptz,
    maintenance_ends_at timestamptz,
    affected_features text check (char_length(affected_features) between 1 and 200),
    withdrawn_at timestamptz,
    created_at timestamptz not null default clock_timestamp(),
    created_by uuid not null references studio_admin_account(id),
    request_key uuid not null,
    request_hash bytea not null check (octet_length(request_hash) = 32),
    unique (created_by, request_key),
    check (
        (kind = 'ACTIVITY' and num_nonnulls(maintenance_starts_at, maintenance_ends_at, affected_features) = 0)
        or (kind = 'MAINTENANCE' and num_nonnulls(maintenance_starts_at, maintenance_ends_at, affected_features) = 3
            and maintenance_ends_at > maintenance_starts_at and maintenance_ends_at > publish_at)
    )
);

create index studio_announcement_visible on studio_announcement (publish_at desc, id desc)
    where withdrawn_at is null;
