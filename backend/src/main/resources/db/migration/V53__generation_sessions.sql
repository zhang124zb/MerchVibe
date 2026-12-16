alter table studio_generation_task
    add column session_id uuid references studio_generation_task(id),
    add constraint studio_generation_session_not_self check (session_id is distinct from id);

create index studio_generation_session_members
    on studio_generation_task(account_id, (coalesce(session_id, id)), created_at desc, id desc);
create index studio_generation_session_roots
    on studio_generation_task(account_id, created_at desc, id desc) where session_id is null;

alter table studio_generation_quote drop constraint studio_quote_asset_source_consistent;
alter table studio_generation_quote add constraint studio_quote_asset_source_consistent check (
    ((reference_asset_id is null and reference_asset_project_id is null)
        or (reference_asset_id is not null and num_nonnulls(reference_asset_project_id, reference_task_media_index) >= 1))
    and num_nonnulls(reference_image_id, image_edit, reference_asset_id) <= 1
);
