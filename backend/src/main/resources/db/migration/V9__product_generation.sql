alter table studio_model_revision
    add column image_input boolean not null default false check (not image_input or type = 'PROMPT');

alter table studio_generation_quote
    add column reference_image_id uuid,
    add column optimizer_model_id uuid references studio_model_revision(id),
    add column optimizer_model_version integer,
    add constraint studio_quote_reference_consistent check (
        num_nonnulls(reference_image_id, optimizer_model_id, optimizer_model_version) = 0
        or (num_nonnulls(reference_image_id, optimizer_model_id, optimizer_model_version) = 3 and optimizer_model_version >= 1)
    );

alter table studio_generation_task
    add column processing_stage text check (
        processing_stage is null or (status = 'RUNNING' and processing_stage in ('UNDERSTANDING', 'GENERATING'))
    );

create table studio_task_reference_image (
    task_id uuid primary key references studio_generation_task(id),
    content_type text not null check (content_type in ('image/png', 'image/jpeg')),
    bytes bytea not null check (octet_length(bytes) between 1 and 5242880)
);
