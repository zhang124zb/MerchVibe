alter table studio_provider_connection
    add column api_mode text check (api_mode in ('ARK', 'OPENAI_COMPATIBLE')),
    add column base_url text,
    add column chat_path text not null default '/chat/completions',
    add column models_path text not null default '/models',
    add column enabled boolean not null default true,
    add column version integer not null default 1 check (version >= 1),
    add column route_version integer not null default 1 check (route_version >= 1),
    add column updated_by uuid references studio_admin_account(id),
    add column credential_cipher bytea,
    add column credential_updated_at timestamptz,
    add constraint studio_provider_managed_complete check (api_mode is null or base_url is not null),
    add constraint studio_provider_cipher_envelope check
        (credential_cipher is null or octet_length(credential_cipher) between 37 and 8220);

-- V3 used generated CHECK names. Select the intended constraint by its definition.
do $$
declare item record;
begin
    for item in select conname from pg_constraint
        where conrelid = 'studio_provider_connection'::regclass and contype = 'c'
          and pg_get_constraintdef(oid) like '%vendor%'
    loop execute format('alter table studio_provider_connection drop constraint %I', item.conname); end loop;
    for item in select conname from pg_constraint
        where conrelid = 'studio_model_revision'::regclass and contype = 'c'
          and (pg_get_constraintdef(oid) like '%type%' or pg_get_constraintdef(oid) like '%cost%')
    loop execute format('alter table studio_model_revision drop constraint %I', item.conname); end loop;
    for item in select conname from pg_constraint
        where conrelid = 'studio_model_access_policy'::regclass and contype = 'c'
          and pg_get_constraintdef(oid) like '%subject_selector%'
    loop execute format('alter table studio_model_access_policy drop constraint %I', item.conname); end loop;
end;
$$;

alter table studio_provider_connection add constraint studio_provider_vendor
    check (vendor in ('VOLCENGINE_ARK', 'OPENAI_COMPATIBLE'));
alter table studio_model_revision
    add column priority integer not null default 100 check (priority between 0 and 10000),
    add column provider_version integer not null default 1 check (provider_version >= 1),
    add constraint studio_model_type check (type in ('IMAGE', 'VIDEO', 'PROMPT')),
    add constraint studio_model_cost check
        ((type = 'PROMPT' and cost between 0 and 10000) or (type <> 'PROMPT' and cost between 1 and 10000)),
    add constraint studio_model_specs check
        ((type = 'IMAGE' and quality in ('1K', '2K') and duration is null)
        or (type = 'VIDEO' and quality in ('480P', '720P', '1080P') and duration between 4 and 12 and duration is not null)
        or (type = 'PROMPT' and quality = 'TEXT' and ratio = '1:1' and duration is null));
alter table studio_model_access_policy add constraint studio_policy_subject
    check ((subject_type = 'USER' and subject_account_id is not null and subject_selector = '')
        or (subject_type = 'TASK' and subject_account_id is null and subject_selector in ('IMAGE', 'VIDEO', 'PROMPT'))
        or (subject_type = 'GROUP' and subject_account_id is null and subject_selector = 'ALL_USERS'));
