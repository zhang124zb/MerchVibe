alter table studio_generation_task
    add column first_claimed_at timestamptz,
    add column preparation_started_at timestamptz,
    add column generation_started_at timestamptz,
    add column delivery_started_at timestamptz;
