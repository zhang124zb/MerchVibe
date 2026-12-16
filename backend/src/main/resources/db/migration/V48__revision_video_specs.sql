alter table studio_model_revision drop constraint studio_model_specs;
alter table studio_model_revision add constraint studio_model_specs check (
    (type = 'IMAGE' and quality in ('1K', '2K', '4K') and duration is null and video_specs is null)
    or (type = 'PROMPT' and quality = 'TEXT' and ratio = '1:1' and duration is null and video_specs is null)
    or (type = 'VIDEO' and quality in ('480P', '720P', '768P', '1080P') and duration is not null and (
        (video_specs is null and duration between 4 and 12)
        or (video_specs is not null and jsonb_typeof(video_specs) = 'array' and duration between 2 and 60)
    ))
);

alter table studio_model_revision add column replaces_model_id uuid references studio_model_revision(id);
alter table studio_model_revision add constraint studio_video_revision_replacement
    check (replaces_model_id is null or (type = 'VIDEO' and replaces_model_id <> id));
create unique index studio_video_revision_live_replacement on studio_model_revision(replaces_model_id)
    where replaces_model_id is not null and status = 'PUBLISHED';
