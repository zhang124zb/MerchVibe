alter table studio_wallet
    drop constraint studio_wallet_plan_check,
    alter column plan set default 'FREE',
    add constraint studio_wallet_plan_check check (plan in ('FREE', 'BASIC', 'PRO', 'FLAGSHIP')),
    add column preferred_generation_mode text check (preferred_generation_mode in ('HIGH_SPEED', 'ECONOMY'));

update studio_wallet set plan = 'FREE' where plan = 'BASIC';

alter table studio_wallet_adjustment
    drop constraint studio_wallet_adjustment_plan_check,
    add constraint studio_wallet_adjustment_plan_check check (plan in ('FREE', 'BASIC', 'PRO', 'FLAGSHIP'));

alter table studio_model_revision drop constraint studio_model_revision_mode_check;

-- The former media workflow is the economy route. Keep flagship models on the high-speed route.
update studio_model_revision set mode = 'ECONOMY' where type in ('IMAGE', 'VIDEO') and tier in ('BASIC', 'PRO');

alter table studio_model_revision add constraint studio_model_revision_mode_check check (
    (type = 'PROMPT' and mode = 'HIGH_SPEED')
    or (type in ('IMAGE', 'VIDEO') and mode = 'HIGH_SPEED' and tier in ('PRO', 'FLAGSHIP'))
    or (type in ('IMAGE', 'VIDEO') and mode = 'ECONOMY' and tier in ('BASIC', 'PRO'))
);

alter table studio_generation_quote add column generation_mode text;
update studio_generation_quote q set generation_mode = m.mode from studio_model_revision m where q.model_id = m.id;
alter table studio_generation_quote
    alter column generation_mode set not null,
    add constraint studio_quote_generation_mode check (generation_mode in ('HIGH_SPEED', 'ECONOMY'));

alter table studio_generation_task add column generation_plan text;
update studio_generation_task t set generation_plan = w.plan from studio_wallet w where t.account_id = w.account_id;
alter table studio_generation_task
    alter column generation_plan set not null,
    add constraint studio_task_generation_plan check (generation_plan in ('FREE', 'BASIC', 'PRO', 'FLAGSHIP'));
