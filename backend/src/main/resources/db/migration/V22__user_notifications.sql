create table studio_notification (
    id uuid primary key default gen_random_uuid(),
    account_id uuid not null references studio_account(id) on delete cascade,
    category text not null,
    event_type text not null,
    source_id uuid not null,
    title text not null,
    body text not null,
    created_at timestamptz not null default clock_timestamp(),
    read_at timestamptz,
    unique (account_id, event_type, source_id),
    check (
        (category = 'QUEUE' and event_type in ('ECONOMY_SUBMITTED', 'ECONOMY_STARTED'))
        or (category = 'GENERATION' and event_type in ('HIGH_SPEED_SUBMITTED', 'HIGH_SPEED_STARTED', 'TASK_SUCCEEDED', 'TASK_FAILED'))
        or (category = 'POINTS' and event_type in ('POINTS_GRANTED', 'RECHARGE_CREDITED'))
    )
);

create index studio_notification_feed on studio_notification (account_id, created_at desc, id desc);
create index studio_notification_unread on studio_notification (account_id) where read_at is null;

create table studio_announcement_receipt (
    account_id uuid not null references studio_account(id) on delete cascade,
    announcement_id uuid not null references studio_announcement(id) on delete cascade,
    read_at timestamptz not null default clock_timestamp(),
    primary key (account_id, announcement_id)
);
