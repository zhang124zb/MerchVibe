alter table studio_asset_project
    add column kind text not null default 'PRODUCT' check (kind in ('PRODUCT', 'PERSON')),
    add column category text not null default '' check (char_length(category) <= 60),
    add column code text not null default '' check (char_length(code) <= 60),
    add column tags jsonb not null default '[]'::jsonb
        check (jsonb_typeof(tags) = 'array' and jsonb_array_length(tags) <= 12),
    add column description text not null default '' check (char_length(description) <= 2000),
    add column voice_id text check (char_length(voice_id) between 1 and 120),
    add column cover_item_id uuid;

alter table studio_asset_project_item
    add column role text not null default 'OTHER' check (role ~ '^[A-Z][A-Z0-9_]{0,31}$'),
    add unique (project_id, account_id, id);

alter table studio_asset_project add constraint studio_asset_project_cover
    foreign key (id, account_id, cover_item_id)
    references studio_asset_project_item (project_id, account_id, id)
    on delete set null (cover_item_id);

create index studio_asset_project_kind_list on studio_asset_project(account_id, kind, updated_at desc, id);

-- Direct library uploads have an account owner and do not need a canvas.
alter table studio_canvas_asset alter column project_id drop not null;
alter table studio_canvas_asset add constraint studio_canvas_asset_owner
    foreign key (account_id) references studio_account(id) on delete cascade;
create index studio_canvas_asset_standalone_owner on studio_canvas_asset(account_id) where project_id is null;

do $$
begin
    if exists (select 1 from pg_roles where rolname = 'studio_user_api') then
        grant update (title, kind, category, code, tags, description, voice_id, cover_item_id)
            on studio_asset_project to studio_user_api;
        grant update (label, role) on studio_asset_project_item to studio_user_api;
    end if;
end;
$$;
