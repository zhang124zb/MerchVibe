alter table studio_generation_quote
    add column video_edit jsonb,
    add column reference_task_media_index integer,
    add constraint studio_quote_video_edit_shape check (
        video_edit is null or (
            jsonb_typeof(video_edit) = 'object'
            and num_nonnulls(reference_image_id, reference_asset_id, image_edit) = 0
        )
    ),
    add constraint studio_quote_reference_task_index check (
        reference_task_media_index is null
        or (reference_asset_id is not null and reference_task_media_index between 0 and 49)
    );

alter table studio_generation_quote drop constraint studio_quote_reference_consistent;
alter table studio_generation_quote add constraint studio_quote_reference_consistent check (
    num_nonnulls(reference_image_id, reference_asset_id, optimizer_model_id, optimizer_model_version) = 0
    or (optimizer_model_id is not null and optimizer_model_version is not null and optimizer_model_version >= 1
        and num_nonnulls(reference_image_id, reference_asset_id, image_edit, video_edit) = 1)
);

create index studio_quote_video_source on studio_generation_quote ((video_edit ->> 'sourceId'))
    where video_edit is not null;
