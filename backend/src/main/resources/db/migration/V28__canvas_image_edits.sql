alter table studio_model_revision add column image_local_edit boolean not null default false;
alter table studio_model_revision add constraint studio_local_edit_model_type
    check (not image_local_edit or (type = 'IMAGE' and not image_input));

alter table studio_generation_quote add column image_edit jsonb;
alter table studio_generation_quote add constraint studio_quote_edit_payload
    check (image_edit is null or (jsonb_typeof(image_edit) = 'object' and reference_image_id is null));

create table studio_canvas_image_version (
    project_id uuid not null,
    account_id uuid not null,
    item_id uuid not null,
    result_task_id uuid not null,
    source_type text not null check (source_type in ('TASK', 'REFERENCE')),
    source_id uuid not null,
    media_index integer not null check (media_index between 0 and 49),
    primary key (project_id, item_id, result_task_id),
    foreign key (project_id, account_id) references studio_canvas_project(id, account_id) on delete cascade
);

create index studio_canvas_image_version_owner on studio_canvas_image_version(account_id, project_id, item_id);
