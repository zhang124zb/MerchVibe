alter table studio_model_revision add column image_specs jsonb;

alter table studio_model_revision add constraint studio_model_image_specs check (
    image_specs is null
    or (type = 'IMAGE' and jsonb_typeof(image_specs) = 'array')
);
