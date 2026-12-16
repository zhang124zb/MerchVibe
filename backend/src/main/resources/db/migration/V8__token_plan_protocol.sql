do $$
declare rule record;
begin
    for rule in select conname from pg_constraint
        where conrelid = 'studio_provider_connection'::regclass and contype = 'c'
          and pg_get_constraintdef(oid) like '%api_mode%'
          and pg_get_constraintdef(oid) not like '%base_url%'
    loop
        execute format('alter table studio_provider_connection drop constraint %I', rule.conname);
    end loop;
end;
$$;

alter table studio_provider_connection
    add constraint studio_provider_api_mode check (api_mode in ('ARK', 'OPENAI_COMPATIBLE', 'TOKEN_PLAN'));
alter table studio_provider_connection drop constraint studio_provider_vendor;
alter table studio_provider_connection
    add constraint studio_provider_vendor check (vendor in ('VOLCENGINE_ARK', 'OPENAI_COMPATIBLE', 'QWEN_TOKEN_PLAN'));
