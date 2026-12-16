ALTER TABLE studio_user_session
    ADD COLUMN device_id uuid NOT NULL DEFAULT gen_random_uuid(),
    ADD COLUMN signed_in_at timestamptz,
    ADD COLUMN device_label text,
    ADD CONSTRAINT studio_user_session_device_unique UNIQUE (device_id),
    ADD CONSTRAINT studio_user_session_device_label CHECK (char_length(device_label) BETWEEN 1 AND 80);

ALTER TABLE studio_user_session ALTER COLUMN signed_in_at SET DEFAULT now();
