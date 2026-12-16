create index studio_generation_task_active_account on studio_generation_task (account_id)
    where status in ('QUEUED', 'RUNNING');
