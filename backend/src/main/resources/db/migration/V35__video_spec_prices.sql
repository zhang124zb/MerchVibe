alter table studio_model_revision add column video_specs jsonb;

alter table studio_model_revision drop constraint studio_model_specs;
alter table studio_model_revision add constraint studio_model_specs check (
    (type = 'IMAGE' and quality in ('1K', '2K') and duration is null and video_specs is null)
    or (type = 'PROMPT' and quality = 'TEXT' and ratio = '1:1' and duration is null and video_specs is null)
    or (type = 'VIDEO' and quality in ('480P', '720P', '1080P') and duration is not null and (
        (video_specs is null and duration between 4 and 12)
        or (video_specs is not null and jsonb_typeof(video_specs) = 'array' and duration in (5, 10, 15, 20, 25, 30))
    ))
);
