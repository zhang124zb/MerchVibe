alter table studio_speech_connection
    add column enabled boolean not null default false,
    add column published_points integer check (published_points between 1 and 1000),
    add column published_revision integer check (published_revision >= 0),
    add column draft_points integer check (draft_points between 1 and 1000),
    add column draft_revision integer check (draft_revision > 0),
    add check (not enabled or credential_cipher is not null),
    add check ((published_points is null) = (published_revision is null)),
    add check ((draft_points is null) = (draft_revision is null)),
    add check (draft_revision is null or draft_revision > coalesce(published_revision, 0));

alter table studio_speech_control add column managed_routing boolean not null default false;

update studio_speech_control set managed_routing = active_provider_id is not null;

update studio_speech_connection connection
set enabled = true
from studio_speech_control control
where connection.provider_id = control.active_provider_id;

update studio_speech_connection connection
set published_points = case when jsonb_typeof(pricing.published_prices -> 'voiceover') = 'number'
        then (pricing.published_prices ->> 'voiceover')::integer else 1 end,
    published_revision = 0
from studio_commerce_skill_pricing pricing;

create view studio_available_speech_connection with (security_barrier = true) as
select provider_id, workspace_id, credential_cipher, version
from studio_speech_connection
where enabled and credential_cipher is not null;

create view studio_voice_model_pricing with (security_barrier = true) as
select provider_id, enabled, coalesce(provider_id = active_provider_id, false) as default_model,
       managed_routing, published_points, published_revision
from studio_speech_connection cross join studio_speech_control;

alter table studio_project_audio_asset
    add column voice_model_id text references studio_speech_connection(provider_id),
    add check (voice_model_id is null or kind = 'VOICE');
