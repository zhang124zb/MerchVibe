create index studio_standalone_video_edit_source
    on studio_generation_quote ((video_edit ->> 'sourceId'))
    where video_edit ->> 'projectId' is null and video_edit is not null;

create or replace function public.studio_media_referenced(p_account uuid, p_type text, p_id uuid)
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
    ) or (p_type = 'TASK' and exists (
        select 1 from public.studio_generation_task child
        join public.studio_generation_quote q on q.id = child.quote_id
        where child.account_id = p_account
          and child.media_deleted_at is null and child.media_cleaned_at is null
          and ((q.image_edit ->> 'projectId' is null
                and q.image_edit ->> 'sourceType' = 'TASK' and q.image_edit ->> 'sourceId' = p_id::text)
            or (q.video_edit ->> 'projectId' is null and q.video_edit ->> 'itemId' is null
                and q.video_edit ->> 'sourceId' = p_id::text))
    ));
$$;
