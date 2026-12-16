-- Legacy edit quotes may have no optimizer. New canvas edits use their image_edit source.
alter table studio_generation_quote drop constraint studio_quote_reference_consistent;
alter table studio_generation_quote add constraint studio_quote_reference_consistent check (
    num_nonnulls(reference_image_id, optimizer_model_id, optimizer_model_version) = 0
    or (optimizer_model_id is not null and optimizer_model_version is not null and optimizer_model_version >= 1
        and num_nonnulls(reference_image_id, image_edit) = 1)
);
