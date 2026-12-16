-- Text-to-image quotes can pin a prompt model without a reference image or edit source.
alter table studio_generation_quote drop constraint studio_quote_reference_consistent;
alter table studio_generation_quote add constraint studio_quote_reference_consistent check (
    num_nonnulls(reference_image_id, reference_asset_id, optimizer_model_id, optimizer_model_version) = 0
    or (optimizer_model_id is not null and optimizer_model_version is not null and optimizer_model_version >= 1
        and num_nonnulls(reference_image_id, reference_asset_id, image_edit, video_edit) <= 1)
);
