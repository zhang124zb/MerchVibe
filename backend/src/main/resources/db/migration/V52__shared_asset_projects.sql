create table studio_asset_project (
    id uuid primary key,
    account_id uuid not null references studio_account(id) on delete cascade,
    title text not null check (char_length(title) between 1 and 80),
    updated_at timestamptz not null default clock_timestamp(),
    unique (id, account_id)
);

create index studio_asset_project_owner_list on studio_asset_project(account_id, updated_at desc, id);

create table studio_asset_project_item (
    id uuid primary key,
    project_id uuid not null,
    account_id uuid not null,
    type text not null check (type in ('IMAGE', 'VIDEO')),
    source_type text not null check (source_type in ('TASK', 'UPLOAD', 'REFERENCE')),
    source_id uuid not null,
    media_index integer not null default 0 check (media_index >= 0),
    label text not null check (char_length(label) between 1 and 90),
    created_at timestamptz not null default clock_timestamp(),
    foreign key (project_id, account_id) references studio_asset_project(id, account_id) on delete cascade,
    unique (project_id, source_type, source_id, media_index),
    check (source_type = 'TASK' or media_index = 0),
    check (source_type <> 'REFERENCE' or type = 'IMAGE')
);

create index studio_asset_item_source on studio_asset_project_item(account_id, source_type, source_id);
create index studio_canvas_version_media_source on studio_canvas_image_version(account_id, source_type, source_id);
create index studio_canvas_items_media on studio_canvas_project using gin (items jsonb_path_ops);

alter table studio_canvas_asset drop constraint studio_canvas_asset_content_type_check;
alter table studio_canvas_asset drop constraint studio_canvas_asset_bytes_check;
alter table studio_canvas_asset add constraint studio_canvas_asset_media_size check (
    (content_type in ('image/jpeg', 'image/png') and octet_length(bytes) between 1 and 5242880)
    or (content_type = 'video/mp4' and octet_length(bytes) between 1 and 26214400)
);

-- Workers and the admin history view need the retention decision, not project contents.
create function public.studio_media_referenced(p_account uuid, p_type text, p_id uuid)
returns boolean
language sql stable security definer
set search_path = pg_catalog, pg_temp
as $$
    select exists (
        select 1 from public.studio_asset_project_item a
        where a.account_id = p_account and a.source_type = p_type and a.source_id = p_id
    ) or exists (
        select 1 from public.studio_canvas_project p
        where p.account_id = p_account
          and p.items @> jsonb_build_array(jsonb_build_object('sourceType', p_type, 'sourceId', p_id::text))
    ) or exists (
        select 1 from public.studio_canvas_image_version v
        join public.studio_canvas_project p on p.id = v.project_id and p.account_id = v.account_id
        where v.account_id = p_account and v.source_type = p_type and v.source_id = p_id
          and p.items @> jsonb_build_array(jsonb_build_object('id', v.item_id::text))
    );
$$;

revoke all on function public.studio_media_referenced(uuid, text, uuid) from public;

-- Install privileges on upgraded databases as well as on fresh installations.
do $$
begin
    if exists (select 1 from pg_roles where rolname = 'studio_user_api') then
        grant select, insert, delete on studio_asset_project to studio_user_api;
        grant update (updated_at) on studio_asset_project to studio_user_api;
        grant select, insert, delete on studio_asset_project_item to studio_user_api;
        grant execute on function public.studio_media_referenced(uuid, text, uuid) to studio_user_api;
    end if;
    if exists (select 1 from pg_roles where rolname = 'studio_worker') then
        grant execute on function public.studio_media_referenced(uuid, text, uuid) to studio_worker;
    end if;
    if exists (select 1 from pg_roles where rolname = 'studio_admin_api') then
        grant execute on function public.studio_media_referenced(uuid, text, uuid) to studio_admin_api;
    end if;
end;
$$;
