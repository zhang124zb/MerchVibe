alter table studio_model_revision add column ratio_options jsonb;

alter table studio_model_revision drop constraint studio_model_revision_ratio_check;
alter table studio_model_revision drop constraint studio_model_specs;
alter table studio_model_revision add constraint studio_model_specs check (
    (type = 'IMAGE' and quality in ('1K', '2K', '4K') and duration is null and video_specs is null)
    or (type = 'PROMPT' and quality = 'TEXT' and ratio = '1:1' and duration is null and video_specs is null)
    or (type = 'VIDEO' and quality in ('480P', '720P', '1080P') and duration is not null and (
        (video_specs is null and duration between 4 and 12)
        or (video_specs is not null and jsonb_typeof(video_specs) = 'array' and duration in (5, 10, 15, 20, 25, 30))
    ))
);

alter table studio_model_revision add constraint studio_model_revision_ratio_check check (
    (type = 'PROMPT' and ratio = '1:1' and ratio_options is null)
    or (type = 'IMAGE' and ratio in ('1:1', '3:2', '2:3', '4:3', '3:4', '5:4', '4:5', '16:9', '9:16', '21:9', '9:21')
        and (ratio_options is null or
            (jsonb_typeof(ratio_options) = 'array' and coalesce(ratio_options ->> 0 = ratio, false)
                and ratio_options <@ '["1:1","3:2","2:3","4:3","3:4","5:4","4:5","16:9","9:16","21:9","9:21"]'::jsonb)))
    or (type = 'VIDEO' and ratio in ('adaptive', '1:1', '16:9', '9:16', '4:3', '3:4', '21:9')
        and (ratio_options is null or
            (jsonb_typeof(ratio_options) = 'array' and coalesce(ratio_options ->> 0 = ratio, false)
                and ratio_options <@ '["adaptive","1:1","16:9","9:16","4:3","3:4","21:9"]'::jsonb)))
);

alter table studio_user_settings
    drop constraint studio_user_settings_image_ratio_check,
    drop constraint studio_user_settings_image_quality_check,
    drop constraint studio_user_settings_video_ratio_check,
    add constraint studio_user_settings_image_ratio_check
        check (image_ratio in ('1:1', '3:2', '2:3', '4:3', '3:4', '5:4', '4:5', '16:9', '9:16', '21:9', '9:21')),
    add constraint studio_user_settings_image_quality_check check (image_quality in ('1K', '2K', '4K')),
    add constraint studio_user_settings_video_ratio_check
        check (video_ratio in ('adaptive', '1:1', '16:9', '9:16', '4:3', '3:4', '21:9'));
