create table studio_user_settings (
    account_id uuid primary key references studio_account(id) on delete cascade,
    image_ratio text check (image_ratio in ('1:1', '16:9', '9:16', '4:3', '3:4')),
    image_quality text check (image_quality in ('1K', '2K')),
    video_ratio text check (video_ratio in ('1:1', '16:9', '9:16', '4:3', '3:4')),
    video_quality text check (video_quality in ('480P', '720P', '1080P')),
    auto_save boolean not null default true,
    auto_cleanup boolean not null default true,
    completion_sound boolean not null default false,
    completion_notification boolean not null default true,
    queue_notification boolean not null default false
);
