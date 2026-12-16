alter table studio_admin_account
    drop constraint studio_admin_account_role_check,
    add constraint studio_admin_account_role_check check (role in ('ADMIN', 'PUBLISHER'));

-- Earlier local packages created this account with the generic administrator role.
update studio_admin_account set role = 'PUBLISHER' where email = 'publisher@guangxu.local';
