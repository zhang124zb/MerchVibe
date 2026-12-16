-- Apply as the migration owner after Flyway. Create the five LOGIN roles separately.
-- Run against the dedicated studio database with this application's tables in public.
BEGIN;

REVOKE CREATE ON SCHEMA public FROM PUBLIC;

GRANT USAGE ON SCHEMA public TO studio_user_api, studio_admin_api, studio_worker, studio_provision_admin, studio_provision_user;

GRANT SELECT ON studio_account TO studio_user_api;
GRANT INSERT (id, email, name, password_hash, registration_source, email_verified_at) ON studio_account TO studio_user_api;
GRANT UPDATE (password_hash, must_change_password, temporary_password_expires_at, email_verified_at) ON studio_account TO studio_user_api;
GRANT INSERT (account_id, credits) ON studio_wallet TO studio_user_api;
GRANT SELECT, INSERT, UPDATE, DELETE ON studio_email_challenge TO studio_user_api;
GRANT SELECT, INSERT ON studio_account, studio_wallet TO studio_provision_user;
GRANT SELECT, INSERT, DELETE ON studio_user_session TO studio_user_api;
GRANT UPDATE (token_hash, expires_at) ON studio_user_session TO studio_user_api;
GRANT SELECT ON studio_user_settings TO studio_user_api;
GRANT INSERT (account_id), UPDATE (image_ratio, image_quality, video_ratio, video_quality, auto_save, auto_cleanup,
    completion_sound, completion_notification, queue_notification, activity_announcement) ON studio_user_settings TO studio_user_api;
GRANT SELECT, INSERT (id, account_id, title, edges, viewport), UPDATE (title, version, items, edges, viewport, updated_at) ON studio_canvas_project TO studio_user_api;
GRANT SELECT, INSERT (id, account_id, title, items, edges), UPDATE (version, items, edges, updated_at) ON studio_canvas_project TO studio_worker;
GRANT SELECT, INSERT ON studio_canvas_image_version TO studio_user_api, studio_worker;
GRANT SELECT, INSERT, DELETE ON studio_canvas_asset TO studio_user_api;
GRANT SELECT, INSERT, DELETE ON studio_asset_project, studio_asset_project_item TO studio_user_api;
GRANT UPDATE (updated_at, title, kind, category, code, tags, description, voice_id, cover_item_id) ON studio_asset_project TO studio_user_api;
GRANT UPDATE (label, role) ON studio_asset_project_item TO studio_user_api;
GRANT EXECUTE ON FUNCTION public.studio_media_referenced(uuid, text, uuid) TO studio_user_api, studio_worker, studio_admin_api;
GRANT SELECT, INSERT, DELETE ON studio_admin_session TO studio_admin_api;
GRANT SELECT ON studio_admin_account TO studio_admin_api;
GRANT EXECUTE ON FUNCTION public.studio_change_release_admin_role(uuid, uuid, text, text),
    public.studio_remove_managed_provider(uuid, uuid, integer) TO studio_admin_api;
GRANT EXECUTE ON FUNCTION public.studio_create_support_account(uuid, uuid, text, text, text),
    public.studio_change_support_password(uuid, text, text) TO studio_admin_api;
GRANT SELECT, INSERT ON studio_admin_account TO studio_provision_admin;
GRANT SELECT, INSERT, UPDATE, DELETE ON studio_auth_rate_limit TO studio_user_api, studio_admin_api;
GRANT SELECT (id, email, enabled) ON studio_account TO studio_worker;
GRANT SELECT (id, email, name, enabled, created_at, must_change_password, temporary_password_expires_at,
    registration_source, email_verified_at) ON studio_account TO studio_admin_api;
GRANT INSERT (id, email, name, password_hash, must_change_password, temporary_password_expires_at) ON studio_account TO studio_admin_api;
GRANT UPDATE (enabled, password_hash, must_change_password, temporary_password_expires_at) ON studio_account TO studio_admin_api;
GRANT INSERT (account_id) ON studio_wallet TO studio_admin_api;
GRANT SELECT (account_id), DELETE ON studio_user_session TO studio_admin_api;

GRANT SELECT ON studio_wallet, studio_catalog_control, studio_provider_connection, studio_model_revision,
    studio_model_access_policy, studio_generation_quote, studio_generation_task
TO studio_user_api, studio_admin_api, studio_worker;
GRANT UPDATE (singleton) ON studio_catalog_control TO studio_user_api, studio_admin_api, studio_worker;

GRANT INSERT ON studio_generation_quote, studio_generation_task TO studio_user_api;
GRANT DELETE ON studio_generation_quote TO studio_user_api;
GRANT INSERT ON studio_task_reference_image TO studio_user_api;
GRANT SELECT (task_id) ON studio_task_reference_image TO studio_user_api, studio_admin_api;
GRANT SELECT ON studio_task_reference_image TO studio_worker;
GRANT DELETE ON studio_task_reference_image TO studio_user_api, studio_admin_api, studio_worker;
GRANT SELECT, INSERT (id, account_id, bytes), DELETE ON studio_commerce_logo TO studio_user_api;
GRANT INSERT ON studio_task_commerce_logo TO studio_user_api;
GRANT EXECUTE ON FUNCTION public.studio_copy_commerce_logo(uuid, uuid) TO studio_user_api;
GRANT SELECT ON studio_task_commerce_logo TO studio_worker;
GRANT SELECT (task_id), DELETE ON studio_task_commerce_logo TO studio_user_api, studio_admin_api, studio_worker;
GRANT SELECT (singleton, published_revision, published_prices) ON studio_commerce_skill_pricing TO studio_user_api;
GRANT SELECT, UPDATE (published_revision, published_prices, draft_revision, draft_prices)
    ON studio_commerce_skill_pricing TO studio_admin_api;
GRANT SELECT, INSERT ON studio_project_audio_asset TO studio_user_api;
GRANT SELECT ON studio_project_audio_asset TO studio_worker;
GRANT SELECT, INSERT, DELETE ON studio_voice_preview_attempt TO studio_user_api;
GRANT UPDATE (completed_at) ON studio_voice_preview_attempt TO studio_user_api;
GRANT SELECT ON studio_active_speech_connection, studio_available_speech_connection, studio_voice_model_pricing TO studio_user_api;
GRANT SELECT, UPDATE (version, workspace_id, credential_cipher, enabled, published_points, published_revision, draft_points, draft_revision)
    ON studio_speech_connection TO studio_admin_api;
GRANT SELECT, UPDATE (active_provider_id, managed_routing) ON studio_speech_control TO studio_admin_api;
GRANT SELECT, INSERT, UPDATE ON studio_prompt_usage TO studio_user_api;
GRANT UPDATE (held, credits, preferred_generation_mode) ON studio_wallet TO studio_user_api;
GRANT UPDATE (held, credits) ON studio_wallet TO studio_worker;
GRANT UPDATE (plan, held, credits) ON studio_wallet TO studio_admin_api;
GRANT UPDATE (status, completed_at, lease_id, lease_until, error_code, result_urls, processing_stage) ON studio_generation_task
TO studio_user_api, studio_admin_api;
GRANT UPDATE (media_deleted_at, storage_state, media_expires_at) ON studio_generation_task TO studio_user_api;
GRANT UPDATE (status, completed_at, available_at, lease_id, lease_until, attempts, error_code, result_urls, upstream_job_id, processing_stage,
    first_claimed_at, preparation_started_at, generation_started_at, delivery_started_at,
    storage_state, media_expires_at, media_cleaned_at, media_cleanup_retry_at,
    poster_attempts, poster_retry_at, poster_ready, canvas_project_id)
ON studio_generation_task TO studio_worker;

GRANT INSERT ON studio_wallet_ledger TO studio_user_api, studio_admin_api, studio_worker;
GRANT SELECT (id, account_id, task_id, prompt_usage_id, operation, amount, created_at) ON studio_wallet_ledger TO studio_user_api;
GRANT SELECT, INSERT, UPDATE ON studio_billing_order, studio_billing_enterprise, studio_billing_lot,
    studio_billing_refund TO studio_user_api;
GRANT SELECT, INSERT ON studio_billing_event TO studio_user_api;
GRANT SELECT ON studio_billing_order,studio_billing_enterprise,studio_billing_lot,studio_billing_refund,studio_billing_event TO studio_admin_api;
GRANT USAGE ON SEQUENCE studio_billing_lot_id_seq,studio_billing_event_id_seq TO studio_user_api;
GRANT EXECUTE ON FUNCTION studio_billing_expire(uuid),studio_billing_plan(uuid,text) TO studio_user_api,studio_admin_api,studio_worker;
GRANT USAGE ON SEQUENCE studio_wallet_ledger_id_seq TO studio_user_api, studio_admin_api, studio_worker;
GRANT SELECT, INSERT ON studio_admin_audit, studio_wallet_adjustment TO studio_admin_api;
GRANT UPDATE (response) ON studio_wallet_adjustment TO studio_admin_api;
GRANT INSERT ON studio_provider_connection, studio_model_revision, studio_model_access_policy TO studio_admin_api;
GRANT UPDATE (status, version, provider_version) ON studio_model_revision TO studio_admin_api;
GRANT UPDATE (name, vendor, channel, api_mode, base_url, chat_path, models_path, enabled, version, route_version,
    updated_by, credential_cipher, credential_updated_at) ON studio_provider_connection TO studio_admin_api;
GRANT UPDATE (enabled) ON studio_model_access_policy TO studio_admin_api;

GRANT SELECT, INSERT ON studio_announcement TO studio_admin_api;
GRANT UPDATE (withdrawn_at) ON studio_announcement TO studio_admin_api;
GRANT SELECT (id, kind, title, body, publish_at, expires_at, maintenance_starts_at,
    maintenance_ends_at, affected_features, withdrawn_at, created_at) ON studio_announcement TO studio_user_api;
GRANT SELECT ON studio_notification TO studio_user_api;
GRANT UPDATE (read_at) ON studio_notification TO studio_user_api;
GRANT INSERT ON studio_notification TO studio_user_api, studio_admin_api, studio_worker;
GRANT SELECT, INSERT ON studio_announcement_receipt TO studio_user_api;

GRANT SELECT ON studio_support_ticket, studio_support_message, studio_support_attachment,
    studio_support_ticket_settlement TO studio_user_api, studio_admin_api;
GRANT INSERT (id, account_id, task_id, category, subject) ON studio_support_ticket TO studio_user_api;
GRANT UPDATE (status, updated_at) ON studio_support_ticket TO studio_user_api, studio_admin_api;
GRANT INSERT (id, ticket_id, author, message) ON studio_support_message TO studio_user_api;
GRANT INSERT (id, ticket_id, author, staff_id, message) ON studio_support_message TO studio_admin_api;
GRANT INSERT (id, ticket_id, content_type, bytes) ON studio_support_attachment TO studio_user_api;

COMMIT;
