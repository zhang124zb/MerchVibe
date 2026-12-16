alter table studio_generation_task
    add column storage_auto_save boolean,
    add column storage_auto_cleanup boolean,
    add column storage_retention_days integer,
    add column storage_state text check (storage_state in ('SAVED', 'TEMPORARY')),
    add column media_expires_at timestamptz,
    add column media_deleted_at timestamptz,
    add column media_cleaned_at timestamptz,
    add column media_cleanup_retry_at timestamptz,
    add constraint studio_task_storage_snapshot check (
        num_nonnulls(storage_auto_save, storage_auto_cleanup, storage_retention_days) = 0
        or (num_nonnulls(storage_auto_save, storage_auto_cleanup, storage_retention_days) = 3
            and storage_retention_days in (7, 30, 90))
    ),
    add constraint studio_task_storage_media check (
        (status = 'SUCCEEDED' or num_nonnulls(storage_state, media_expires_at, media_deleted_at,
            media_cleaned_at, media_cleanup_retry_at) = 0)
        and (storage_state is not null or media_expires_at is null)
        and (storage_state is distinct from 'TEMPORARY' or media_expires_at is not null)
    );

create index studio_task_saved_media on studio_generation_task (account_id, media_expires_at)
    where status = 'SUCCEEDED' and media_deleted_at is null and storage_state is distinct from 'TEMPORARY';

create index studio_task_media_cleanup on studio_generation_task
    ((coalesce(media_deleted_at, media_expires_at)), id)
    where status = 'SUCCEEDED' and media_cleaned_at is null
        and coalesce(media_deleted_at, media_expires_at) is not null;
