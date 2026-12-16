alter table studio_canvas_project
    drop constraint if exists studio_canvas_project_items_check;

alter table studio_canvas_project
    add constraint studio_canvas_project_items_check
        check (jsonb_typeof(items) = 'array' and jsonb_array_length(items) <= 200),
    add column edges jsonb not null default '[]'::jsonb
        check (jsonb_typeof(edges) = 'array' and jsonb_array_length(edges) <= 400),
    add column viewport jsonb
        check (viewport is null or jsonb_typeof(viewport) = 'object');

alter table studio_generation_task
    add column canvas_target_item_id uuid;

create index studio_generation_task_canvas_target
    on studio_generation_task (account_id, canvas_project_id, canvas_target_item_id)
    where canvas_target_item_id is not null and status in ('QUEUED', 'RUNNING');

do $$
begin
    if exists (select 1 from pg_roles where rolname = 'studio_user_api') then
        grant insert (edges, viewport), update (edges, viewport) on studio_canvas_project to studio_user_api;
    end if;
    if exists (select 1 from pg_roles where rolname = 'studio_worker') then
        grant insert (edges), update (edges) on studio_canvas_project to studio_worker;
    end if;
end;
$$;
