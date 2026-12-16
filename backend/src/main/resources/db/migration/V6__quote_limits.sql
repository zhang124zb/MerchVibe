-- Quote expiry and per-account unused-quote limits must not scan retained task history.
create index studio_generation_quote_expiry on studio_generation_quote(expires_at, id);
create index studio_generation_quote_account_expiry on studio_generation_quote(account_id, expires_at, id);
