alter table studio_account
    add column registration_source text not null default 'INTERNAL'
        check (registration_source in ('INTERNAL', 'EMAIL')),
    add column email_verified_at timestamptz,
    add constraint studio_email_registration_verified
        check (registration_source <> 'EMAIL' or email_verified_at is not null);

create table studio_email_challenge (
    email text not null check (char_length(email) between 3 and 254),
    purpose text not null check (purpose in ('REGISTER', 'RESET')),
    code_hash bytea not null check (octet_length(code_hash) = 32),
    issued_at timestamptz not null,
    expires_at timestamptz not null check (expires_at > issued_at),
    failed_attempts integer not null default 0 check (failed_attempts between 0 and 5),
    account_id uuid references studio_account(id),
    credential_fingerprint bytea check (octet_length(credential_fingerprint) = 32),
    primary key (email, purpose),
    check ((purpose = 'REGISTER' and account_id is null and credential_fingerprint is null)
        or (purpose = 'RESET' and account_id is not null and credential_fingerprint is not null))
);
create index studio_email_challenge_expiry on studio_email_challenge (expires_at);

alter table studio_wallet_ledger
    drop constraint studio_wallet_ledger_operation_check,
    drop constraint studio_wallet_ledger_subject,
    add constraint studio_wallet_ledger_subject check (
        (operation = 'GRANT' and adjustment_id is not null and task_id is null and prompt_usage_id is null)
        or (operation in ('HOLD', 'CAPTURE', 'RELEASE') and adjustment_id is null
            and ((task_id is not null and prompt_usage_id is null)
                or (task_id is null and prompt_usage_id is not null)))
        or (operation = 'SIGNUP_BONUS' and amount = 1
            and adjustment_id is null and task_id is null and prompt_usage_id is null)
    );
create unique index studio_wallet_ledger_signup_once on studio_wallet_ledger (account_id)
    where operation = 'SIGNUP_BONUS';
drop index studio_wallet_ledger_activity;
create index studio_wallet_ledger_activity on studio_wallet_ledger (account_id, created_at desc, id desc)
    where operation in ('GRANT', 'CAPTURE', 'SIGNUP_BONUS');

alter table studio_notification
    drop constraint studio_notification_category_event_check,
    add constraint studio_notification_category_event_check check (
        (category = 'QUEUE' and event_type in ('ECONOMY_SUBMITTED', 'ECONOMY_STARTED'))
        or (category = 'GENERATION' and event_type in ('HIGH_SPEED_SUBMITTED', 'HIGH_SPEED_STARTED', 'TASK_SUCCEEDED', 'TASK_FAILED'))
        or (category = 'POINTS' and event_type in ('POINTS_GRANTED', 'RECHARGE_CREDITED', 'SIGNUP_BONUS'))
        or (category = 'MEMBERSHIP' and event_type = 'MEMBERSHIP_CHANGED')
    );
