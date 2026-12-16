-- Existing amounts are in balance units and keep the same value when converted.
-- Use CHECK constraints instead of numeric(p, 2) to reject extra decimal places
-- before PostgreSQL can round the input.
alter table studio_wallet
    alter column credits type numeric,
    alter column held type numeric,
    add constraint studio_wallet_credits_precision
        check (credits <= 9223372036854775807.00 and scale(credits) <= 2),
    add constraint studio_wallet_held_precision check (scale(held) <= 2);

alter table studio_wallet_adjustment
    alter column credits type numeric,
    add constraint studio_wallet_adjustment_credits_precision
        check (credits <= 9223372036854775807.00 and scale(credits) <= 2);

alter table studio_wallet_ledger
    alter column amount type numeric,
    add constraint studio_wallet_ledger_amount_precision
        check (amount <= 9223372036854775807.00 and scale(amount) <= 2);

alter table studio_model_revision
    drop constraint studio_model_cost,
    alter column cost type numeric,
    add constraint studio_model_cost check (scale(cost) <= 2 and (
        (type = 'PROMPT' and cost between 0.00 and 10000.00)
        or (type <> 'PROMPT' and cost between 0.01 and 10000.00)
    ));

alter table studio_generation_quote
    alter column points type numeric,
    add constraint studio_generation_quote_points_precision
        check (points <= 2147483647.00 and scale(points) <= 2);

alter table studio_prompt_usage
    alter column points type numeric,
    add constraint studio_prompt_usage_points_precision check (scale(points) <= 2);

-- JSONB preserves the decimal scale of numeric values. Existing nulls and
-- optional fields keep their meaning.
create function studio_price_scale_is_valid(document jsonb, price_path jsonpath)
returns boolean language sql immutable strict parallel safe
set search_path = pg_catalog
as $$
    select not exists (
        select 1
        from jsonb_path_query(document, price_path) as prices(amount)
        where scale(amount::numeric) > 2
    );
$$;

alter table studio_model_revision
    add constraint studio_model_video_price_precision
        check (studio_price_scale_is_valid(video_specs, '$[*].points ? (@.type() == "number")')),
    add constraint studio_model_image_price_precision
        check (studio_price_scale_is_valid(image_specs, '$[*].points ? (@.type() == "number")'));

alter table studio_commerce_skill_pricing
    add constraint studio_skill_draft_price_precision
        check (studio_price_scale_is_valid(draft_prices, '$.* ? (@.type() == "number")')),
    add constraint studio_skill_published_price_precision
        check (studio_price_scale_is_valid(published_prices, '$.* ? (@.type() == "number")'));

-- PostgreSQL requires replacing the view before changing the type it exposes.
do $$
declare already_granted boolean;
begin
    select exists (
        select 1 from information_schema.table_privileges
        where table_schema = current_schema() and table_name = 'studio_voice_model_pricing'
            and grantee = 'studio_user_api' and privilege_type = 'SELECT'
    ) into already_granted;

    drop view studio_voice_model_pricing;

    alter table studio_speech_connection
        drop constraint studio_speech_connection_published_points_check,
        drop constraint studio_speech_connection_draft_points_check,
        alter column published_points type numeric,
        alter column draft_points type numeric,
        add constraint studio_speech_connection_published_points_check
            check (published_points between 0.01 and 1000.00 and scale(published_points) <= 2),
        add constraint studio_speech_connection_draft_points_check
            check (draft_points between 0.01 and 1000.00 and scale(draft_points) <= 2);

    create view studio_voice_model_pricing with (security_barrier = true) as
    select provider_id, enabled, coalesce(provider_id = active_provider_id, false) as default_model,
           managed_routing, published_points, published_revision
    from studio_speech_connection cross join studio_speech_control;

    if already_granted then
        grant select on studio_voice_model_pricing to studio_user_api;
    end if;
end;
$$;
