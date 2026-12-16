create function public.studio_change_release_admin_role(p_actor uuid, p_target uuid, p_expected text, p_role text)
returns boolean
language plpgsql security definer
set search_path = pg_catalog, pg_temp
as $$
begin
    if p_actor = p_target or p_expected not in ('ADMIN', 'PUBLISHER') or p_role not in ('ADMIN', 'PUBLISHER')
        or p_expected = p_role or not exists (
            select 1 from public.studio_admin_account a
            where a.id = p_actor and a.enabled and a.role = 'ADMIN' and not a.must_change_password
        ) then
        return false;
    end if;
    update public.studio_admin_account
    set role = p_role
    where id = p_target and role = p_expected and enabled and provisioned_by is null and not must_change_password;
    if not found then return false; end if;
    delete from public.studio_admin_session where account_id = p_target;
    return true;
end
$$;

create function public.studio_remove_managed_provider(p_actor uuid, p_target uuid, p_version integer)
returns boolean
language sql security definer
set search_path = pg_catalog, pg_temp
as $$
    with deleted as (
        delete from public.studio_provider_connection c
        where c.id = p_target and c.version = p_version and c.api_mode is not null
            and exists (
                select 1 from public.studio_admin_account a
                where a.id = p_actor and a.enabled and a.role = 'ADMIN' and not a.must_change_password
            )
            and not exists (select 1 from public.studio_model_revision m where m.provider_id = c.id)
        returning 1
    )
    select exists (select 1 from deleted)
$$;

revoke all on function public.studio_change_release_admin_role(uuid, uuid, text, text) from public;
revoke all on function public.studio_remove_managed_provider(uuid, uuid, integer) from public;
