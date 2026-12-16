create table studio_support_ticket (
    id uuid primary key,
    account_id uuid not null references studio_account(id),
    task_id uuid references studio_generation_task(id),
    category text not null check (category in ('GENERATION', 'POINTS', 'ACCOUNT', 'WORKS', 'OTHER')),
    subject text not null check (char_length(subject) between 1 and 80),
    status text not null default 'OPEN' check (status in ('OPEN', 'IN_PROGRESS', 'WAITING_USER', 'RESOLVED')),
    created_at timestamptz not null default clock_timestamp(),
    updated_at timestamptz not null default clock_timestamp()
);

create unique index studio_support_active_task_ticket on studio_support_ticket(account_id, task_id)
    where status <> 'RESOLVED' and task_id is not null;
create index studio_support_ticket_account_recent on studio_support_ticket(account_id, updated_at desc, id);
create index studio_support_ticket_queue on studio_support_ticket(status, updated_at desc, id);

create table studio_support_message (
    id uuid primary key,
    ticket_id uuid not null references studio_support_ticket(id),
    author text not null check (author in ('USER', 'SUPPORT')),
    staff_id uuid references studio_admin_account(id),
    message text not null check (char_length(message) between 1 and 2000),
    created_at timestamptz not null default clock_timestamp(),
    check ((author = 'SUPPORT') = (staff_id is not null))
);

create index studio_support_message_ticket on studio_support_message(ticket_id, created_at, id);

create table studio_support_attachment (
    id uuid primary key,
    ticket_id uuid not null references studio_support_ticket(id),
    content_type text not null check (content_type in ('image/png', 'image/jpeg')),
    bytes bytea not null check (octet_length(bytes) between 1 and 5242880),
    created_at timestamptz not null default clock_timestamp()
);

create index studio_support_attachment_ticket on studio_support_attachment(ticket_id, created_at, id);

-- Expose only the ledger state of a task attached to its owner's existing ticket.
create view studio_support_ticket_settlement with (security_barrier = true) as
    select s.id as ticket_id, s.account_id,
        case when bool_or(l.operation = 'CAPTURE') then 'CAPTURED'
             when bool_or(l.operation = 'RELEASE') then 'RELEASED'
             when bool_or(l.operation = 'HOLD') then 'HELD' end as settlement
    from studio_support_ticket s
    join studio_wallet_ledger l on l.task_id = s.task_id and l.account_id = s.account_id
    group by s.id, s.account_id;
