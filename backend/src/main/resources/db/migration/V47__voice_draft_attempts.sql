alter table studio_voice_preview_attempt
    add column operation text not null default 'PREVIEW'
    check (operation in ('PREVIEW', 'DRAFT'));
