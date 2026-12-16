alter table studio_prompt_usage
    add column request_key text,
    add column request_fingerprint bytea,
    add column result_cipher bytea,
    add column result_expires_at timestamptz,
    add constraint studio_prompt_request_identity check (
        (request_key is null and request_fingerprint is null)
        or (request_key is not null and request_fingerprint is not null
            and request_key ~ '^[A-Za-z0-9._:-]{1,128}$' and octet_length(request_fingerprint) = 32)
    ),
    add constraint studio_prompt_result_envelope check (
        result_cipher is null or (request_key is not null and status = 'SUCCEEDED'
            and result_expires_at is not null and octet_length(result_cipher) between 30 and 8221)
    );
create unique index studio_prompt_request_unique on studio_prompt_usage(account_id, request_key)
    where request_key is not null;
create index studio_prompt_result_expiry on studio_prompt_usage(result_expires_at, id)
    where result_cipher is not null;
