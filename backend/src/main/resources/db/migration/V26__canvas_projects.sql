create table studio_canvas_project (
    id uuid primary key,
    account_id uuid not null references studio_account(id) on delete cascade,
    title text not null check (char_length(title) between 1 and 80),
    version integer not null default 1 check (version > 0),
    items jsonb not null default '[]'::jsonb check (jsonb_typeof(items) = 'array' and jsonb_array_length(items) <= 50),
    updated_at timestamptz not null default clock_timestamp()
);

create index studio_canvas_project_owner_updated on studio_canvas_project (account_id, updated_at desc, id);
