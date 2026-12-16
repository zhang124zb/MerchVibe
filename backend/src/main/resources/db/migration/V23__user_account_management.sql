alter table studio_account
    add column must_change_password boolean not null default false,
    add column temporary_password_expires_at timestamptz,
    add constraint studio_account_temporary_password_state
        check (must_change_password = (temporary_password_expires_at is not null));

create index studio_account_recent on studio_account (created_at desc, id desc);
