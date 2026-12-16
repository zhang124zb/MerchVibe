alter table studio_admin_account
    drop constraint studio_admin_account_role_check,
    add constraint studio_admin_account_role_check check (role in ('ADMIN', 'PUBLISHER', 'SUPPORT'));

alter table studio_notification
    add column support_ticket_id uuid,
    drop constraint studio_notification_category_event_check,
    add constraint studio_notification_category_event_check check (
        (category = 'QUEUE' and event_type in ('ECONOMY_SUBMITTED', 'ECONOMY_STARTED'))
        or (category = 'GENERATION' and event_type in ('HIGH_SPEED_SUBMITTED', 'HIGH_SPEED_STARTED', 'TASK_SUCCEEDED', 'TASK_FAILED'))
        or (category = 'POINTS' and event_type in ('POINTS_GRANTED', 'RECHARGE_CREDITED', 'SIGNUP_BONUS'))
        or (category = 'MEMBERSHIP' and event_type = 'MEMBERSHIP_CHANGED')
        or (category = 'SUPPORT' and event_type in ('SUPPORT_UPDATED', 'SUPPORT_RESOLVED'))
    ),
    add constraint studio_notification_support_link_check check ((category = 'SUPPORT') = (support_ticket_id is not null));
