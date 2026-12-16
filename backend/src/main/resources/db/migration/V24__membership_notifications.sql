alter table studio_notification
    drop constraint studio_notification_check,
    add constraint studio_notification_category_event_check check (
        (category = 'QUEUE' and event_type in ('ECONOMY_SUBMITTED', 'ECONOMY_STARTED'))
        or (category = 'GENERATION' and event_type in ('HIGH_SPEED_SUBMITTED', 'HIGH_SPEED_STARTED', 'TASK_SUCCEEDED', 'TASK_FAILED'))
        or (category = 'POINTS' and event_type in ('POINTS_GRANTED', 'RECHARGE_CREDITED'))
        or (category = 'MEMBERSHIP' and event_type = 'MEMBERSHIP_CHANGED')
    );
