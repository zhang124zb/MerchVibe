-- A video first frame may be sent directly without a separate vision analyzer.
-- Keep the existing no-reference and pinned-optimizer cases. The service layer
-- restricts this new no-optimizer reference case to VIDEO generation.
alter table studio_generation_quote drop constraint studio_quote_reference_consistent;
alter table studio_generation_quote add constraint studio_quote_reference_consistent check (
    num_nonnulls(reference_image_id, reference_asset_id, optimizer_model_id, optimizer_model_version) = 0
    or (optimizer_model_id is not null and optimizer_model_version is not null and optimizer_model_version >= 1
        and num_nonnulls(reference_image_id, reference_asset_id, image_edit, video_edit) <= 1)
    or (num_nonnulls(reference_image_id, reference_asset_id) = 1
        and optimizer_model_id is null and optimizer_model_version is null
        and image_edit is null and video_edit is null)
);
