alter table studio_model_access_policy drop constraint studio_policy_subject;

alter table studio_model_access_policy add constraint studio_policy_subject
    check ((subject_type = 'USER' and subject_account_id is not null and subject_selector = '')
        or (subject_type = 'TASK' and subject_account_id is null and subject_selector in ('IMAGE', 'VIDEO', 'PROMPT'))
        or (subject_type = 'GROUP' and subject_account_id is null
            and subject_selector in ('ALL_USERS', 'FREE', 'BASIC', 'PRO', 'FLAGSHIP')));

-- Historical ALLOW rows were inert. Keep them for reference without activating unreviewed grants.
update studio_model_access_policy set enabled = false where effect = 'ALLOW' and enabled;

-- Existing paid model access becomes explicit and can be suspended to enforce a narrower allowlist.
insert into studio_model_access_policy (id, name, subject_type, subject_selector, tier, effect)
values
    (gen_random_uuid(), '专业账户 · 基础模型', 'GROUP', 'PRO', 'BASIC', 'ALLOW'),
    (gen_random_uuid(), '专业账户 · 专业模型', 'GROUP', 'PRO', 'PRO', 'ALLOW'),
    (gen_random_uuid(), '旗舰账户 · 基础模型', 'GROUP', 'FLAGSHIP', 'BASIC', 'ALLOW'),
    (gen_random_uuid(), '旗舰账户 · 专业模型', 'GROUP', 'FLAGSHIP', 'PRO', 'ALLOW'),
    (gen_random_uuid(), '旗舰账户 · 旗舰模型', 'GROUP', 'FLAGSHIP', 'FLAGSHIP', 'ALLOW');
