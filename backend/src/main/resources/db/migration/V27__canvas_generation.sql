alter table studio_canvas_project add unique (id, account_id);

alter table studio_generation_task
    add column create_canvas_project boolean not null default false,
    add column canvas_project_id uuid,
    add foreign key (canvas_project_id, account_id) references studio_canvas_project (id, account_id),
    add check (not create_canvas_project or canvas_project_id is null or status = 'SUCCEEDED');

create index studio_generation_task_canvas_history
    on studio_generation_task (canvas_project_id, created_at desc, id desc)
    where canvas_project_id is not null;
