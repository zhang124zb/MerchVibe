alter table studio_provider_connection drop constraint studio_provider_api_mode;
alter table studio_provider_connection add constraint studio_provider_api_mode check (api_mode in (
    'ARK', 'OPENAI_COMPATIBLE', 'TOKEN_PLAN', 'QWEN_METERED', 'ARK_AGENT_PLAN', 'MINIMAX', 'KLING',
    'ZHIPU_IMAGE', 'OPENROUTER_MEDIA', 'TOKENDANCE_ARK', 'TOKENDANCE_MINIMAX'));

alter table studio_provider_connection drop constraint studio_provider_vendor;
alter table studio_provider_connection add constraint studio_provider_vendor check (vendor in (
    'VOLCENGINE_ARK', 'OPENAI_COMPATIBLE', 'QWEN_TOKEN_PLAN', 'QWEN_METERED', 'MINIMAX', 'KLING',
    'ZHIPU_IMAGE', 'OPENROUTER_MEDIA', 'TOKENDANCE_ARK', 'TOKENDANCE_MINIMAX'));

alter table studio_provider_connection drop constraint studio_provider_connection_channel_check;
alter table studio_provider_connection add constraint studio_provider_connection_channel_check
    check (channel in ('OFFICIAL', 'AGGREGATOR'));

alter table studio_model_revision drop constraint studio_model_specs;
alter table studio_model_revision add constraint studio_model_specs check (
    (type = 'IMAGE' and quality in ('1K', '2K', '4K') and duration is null and video_specs is null)
    or (type = 'PROMPT' and quality = 'TEXT' and ratio = '1:1' and duration is null and video_specs is null)
    or (type = 'VIDEO' and quality in ('480P', '720P', '768P', '1080P') and duration is not null and (
        (video_specs is null and duration between 4 and 12)
        or (video_specs is not null and jsonb_typeof(video_specs) = 'array' and duration in (5, 6, 10, 15, 20, 25, 30))
    ))
);

alter table studio_user_settings drop constraint studio_user_settings_video_quality_check;
alter table studio_user_settings add constraint studio_user_settings_video_quality_check
    check (video_quality in ('480P', '720P', '768P', '1080P'));
