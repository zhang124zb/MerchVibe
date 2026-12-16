create table studio_canvas_asset (
    id uuid primary key,
    project_id uuid not null,
    account_id uuid not null,
    content_type text not null check (content_type in ('image/jpeg', 'image/png')),
    bytes bytea not null check (octet_length(bytes) between 1 and 5242880),
    created_at timestamptz not null default clock_timestamp(),
    foreign key (project_id, account_id) references studio_canvas_project(id, account_id) on delete cascade
);

create index studio_canvas_asset_project_created on studio_canvas_asset(project_id, created_at desc, id);

alter table studio_canvas_image_version drop constraint studio_canvas_image_version_source_type_check;
alter table studio_canvas_image_version add constraint studio_canvas_image_version_source_type_check
    check (source_type in ('TASK', 'REFERENCE', 'UPLOAD'));

create index studio_canvas_image_version_uploaded_source on studio_canvas_image_version(project_id, source_id)
    where source_type = 'UPLOAD';

alter table studio_generation_quote
    add column reference_asset_project_id uuid,
    add column reference_asset_id uuid,
    add constraint studio_quote_asset_source_consistent check (
        (reference_asset_project_id is null) = (reference_asset_id is null)
        and num_nonnulls(reference_image_id, image_edit, reference_asset_id) <= 1
    );

alter table studio_generation_quote drop constraint studio_quote_reference_consistent;
alter table studio_generation_quote add constraint studio_quote_reference_consistent check (
    num_nonnulls(reference_image_id, reference_asset_id, optimizer_model_id, optimizer_model_version) = 0
    or (optimizer_model_id is not null and optimizer_model_version is not null and optimizer_model_version >= 1
        and num_nonnulls(reference_image_id, reference_asset_id, image_edit) = 1)
);
