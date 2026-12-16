alter table studio_generation_task
    add column poster_attempts smallint not null default 0 check (poster_attempts between 0 and 3),
    add column poster_retry_at timestamptz,
    add column poster_ready boolean not null default false,
    add constraint studio_task_poster_state check (
        status = 'SUCCEEDED' or (poster_attempts = 0 and poster_retry_at is null and not poster_ready)
    );

create index studio_task_video_poster_backfill on studio_generation_task (completed_at, id)
    where status = 'SUCCEEDED' and media_deleted_at is null and media_cleaned_at is null
        and not poster_ready and poster_attempts < 3;
