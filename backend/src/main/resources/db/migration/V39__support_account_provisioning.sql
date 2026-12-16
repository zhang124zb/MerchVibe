alter table public.studio_admin_account
    add column provisioned_by uuid references public.studio_admin_account(id),
    add column must_change_password boolean not null default false,
    add column temporary_password_expires_at timestamptz,
    add constraint studio_admin_account_provisioner_role_check
        check (provisioned_by is null or role = 'SUPPORT'),
    add constraint studio_admin_account_temporary_password_check
        check (must_change_password = (temporary_password_expires_at is not null)
            and (not must_change_password or provisioned_by is not null));

create function public.studio_create_support_account(
    p_actor uuid, p_id uuid, p_email text, p_name text, p_hash text
)
returns table (
    id uuid, email text, name text, enabled boolean, must_change_password boolean,
    temporary_password_expires_at timestamptz, created_at timestamptz
)
language sql security definer
set search_path = pg_catalog, pg_temp
as $$
    insert into public.studio_admin_account as account (
        id, email, name, password_hash, role, provisioned_by, must_change_password, temporary_password_expires_at
    )
    select p_id, p_email, p_name, p_hash, 'SUPPORT', p_actor, true, clock_timestamp() + interval '24 hours'
    where exists (
        select 1 from public.studio_admin_account actor
        where actor.id = p_actor and actor.enabled and actor.role = 'ADMIN'
    )
    on conflict (email) do nothing
    returning account.id, account.email, account.name, account.enabled, account.must_change_password,
        account.temporary_password_expires_at, account.created_at;
$$;

create function public.studio_change_support_password(p_id uuid, p_old_hash text, p_new_hash text)
returns boolean
language sql security definer
set search_path = pg_catalog, pg_temp
as $$
    with changed as (
        update public.studio_admin_account as account
        set password_hash = p_new_hash, must_change_password = false, temporary_password_expires_at = null
        where account.id = p_id and account.enabled and account.role = 'SUPPORT' and account.provisioned_by is not null
            and account.must_change_password and account.temporary_password_expires_at > clock_timestamp()
            and account.password_hash = p_old_hash
        returning 1
    )
    select exists (select 1 from changed);
$$;

revoke all on function public.studio_create_support_account(uuid, uuid, text, text, text) from public;
revoke all on function public.studio_change_support_password(uuid, text, text) from public;
