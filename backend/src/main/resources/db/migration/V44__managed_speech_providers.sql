create table studio_speech_connection (
    provider_id text primary key check (provider_id in ('cosyvoice', 'qwen-direct')),
    version integer not null default 0 check (version >= 0),
    workspace_id text check (workspace_id ~ '^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$'),
    credential_cipher bytea check (octet_length(credential_cipher) between 30 and 529),
    check ((workspace_id is not null) = (provider_id = 'cosyvoice' and credential_cipher is not null))
);

insert into studio_speech_connection (provider_id) values ('cosyvoice'), ('qwen-direct');

create table studio_speech_control (
    singleton boolean primary key default true check (singleton),
    active_provider_id text references studio_speech_connection(provider_id)
);

insert into studio_speech_control default values;

create view studio_active_speech_connection with (security_barrier = true) as
select speech.provider_id, speech.workspace_id, speech.credential_cipher, speech.version
from studio_speech_control settings
join studio_speech_connection speech on speech.provider_id = settings.active_provider_id
where speech.credential_cipher is not null;
