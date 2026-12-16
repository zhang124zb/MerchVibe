create table studio_project_audio_asset (
    id uuid primary key,
    project_id uuid not null references studio_canvas_project(id) on delete cascade,
    account_id uuid not null references studio_account(id) on delete cascade,
    kind text not null check (kind in ('MUSIC','VOICE')),
    content_type text not null check (content_type in ('audio/mpeg','audio/wav')),
    duration_ms integer not null check (duration_ms between 1 and 600000),
    bytes bytea not null check (octet_length(bytes) between 1 and 20971520),
    fingerprint bytea not null check (octet_length(fingerprint) = 32),
    cues jsonb not null default '[]'::jsonb check (jsonb_typeof(cues) = 'array'),
    created_at timestamptz not null default clock_timestamp(),
    unique (project_id, account_id, kind, fingerprint),
    check ((kind = 'VOICE') = (jsonb_array_length(cues) > 0))
);

create table studio_voice_preview_attempt (
    id uuid primary key,
    account_id uuid not null references studio_account(id) on delete cascade,
    project_id uuid not null,
    created_at timestamptz not null default clock_timestamp(),
    completed_at timestamptz
);

create index studio_voice_preview_attempt_account_created
    on studio_voice_preview_attempt (account_id, created_at);
create index studio_voice_preview_attempt_created
    on studio_voice_preview_attempt (created_at);

create function public.studio_copy_commerce_logo(target uuid, source uuid) returns boolean
language sql security definer set search_path = pg_catalog, public as $$
    with copied as (
        insert into public.studio_task_commerce_logo (task_id, bytes)
        select candidate.id, l.bytes
        from public.studio_task_commerce_logo l
        join public.studio_generation_task prior on prior.id = l.task_id
        join public.studio_generation_quote prior_quote on prior_quote.id = prior.quote_id
        join public.studio_generation_task candidate on candidate.id = target and candidate.account_id = prior.account_id
        join public.studio_generation_quote candidate_quote on candidate_quote.id = candidate.quote_id
        where l.task_id = source and prior.status = 'SUCCEEDED' and candidate.status = 'QUEUED'
          and candidate_quote.params #>> '{commerceSource,sourceId}' = prior.id::text
          and candidate_quote.params #>> '{commerce,logoImageId}' = prior_quote.params #>> '{commerce,logoImageId}'
        returning task_id
    )
    select exists(select 1 from copied)
$$;
revoke execute on function public.studio_copy_commerce_logo(uuid, uuid) from public;
