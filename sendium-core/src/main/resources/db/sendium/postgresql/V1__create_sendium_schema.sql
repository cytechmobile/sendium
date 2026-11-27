-- Fresh-schema installation only: never silently strand records from the previous layout.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = 'sendium_dlr') THEN
        RAISE EXCEPTION 'sendiumSchema|error|reason:legacySchemaPresent|action:useFreshDatabase';
    END IF;
END
$$;

CREATE SCHEMA IF NOT EXISTS sendium;

CREATE TABLE sendium.dlr_message (
    gateway_message_id UUID PRIMARY KEY,
    account_id TEXT,
    system_id TEXT,
    source_address TEXT,
    destination_address TEXT,
    provider_name TEXT,
    provider_message_id TEXT,
    forward_dlr_url TEXT,
    http_callback_format TEXT NOT NULL DEFAULT 'KANNEL_GET',
    dlr_mask INTEGER NOT NULL DEFAULT 3 CHECK (dlr_mask BETWEEN 0 AND 3),
    reassembled_parts TEXT[],
    provider_status TEXT NOT NULL,
    dlr_state INTEGER,
    error_code TEXT,
    delivery_channel TEXT NOT NULL,
    delivery_status TEXT NOT NULL,
    delivery_attempt_count INTEGER NOT NULL DEFAULT 0,
    last_attempt_at TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ,
    claimed_until TIMESTAMPTZ,
    last_delivery_result TEXT,
    resolved_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT dlr_message_provider_pair_check
        CHECK ((provider_name IS NULL) = (provider_message_id IS NULL)),
    CONSTRAINT dlr_message_provider_name_not_blank
        CHECK (provider_name IS NULL OR provider_name !~ '^[[:space:]]*$'),
    CONSTRAINT dlr_message_provider_message_id_not_blank
        CHECK (provider_message_id IS NULL OR provider_message_id !~ '^[[:space:]]*$'),
    CONSTRAINT dlr_message_provider_status_check
        CHECK (provider_status IN ('SENT', 'DELIVERED', 'FAILED')),
    CONSTRAINT dlr_message_delivery_channel_check
        CHECK (delivery_channel IN ('HTTP', 'SMPP')),
    CONSTRAINT dlr_message_http_callback_format_check
        CHECK (http_callback_format IN ('KANNEL_GET', 'JSON_POST')),
    CONSTRAINT dlr_message_delivery_status_check
        CHECK (delivery_status IN ('WAITING_PROVIDER', 'PENDING', 'FAILED')),
    CONSTRAINT dlr_message_delivery_attempt_count_check
        CHECK (delivery_attempt_count >= 0),
    CONSTRAINT dlr_message_http_url_check
        CHECK (delivery_channel <> 'HTTP' OR
               (forward_dlr_url IS NOT NULL AND forward_dlr_url !~ '^[[:space:]]*$')),
    CONSTRAINT dlr_message_smpp_system_id_check
        CHECK (delivery_channel <> 'SMPP' OR
               (system_id IS NOT NULL AND system_id !~ '^[[:space:]]*$')),
    CONSTRAINT dlr_message_provider_outcome_check
        CHECK ((provider_status = 'SENT' AND delivery_status = 'WAITING_PROVIDER'
                    AND dlr_state IS NULL AND resolved_at IS NULL
                    AND delivery_attempt_count = 0)
               OR (provider_status IN ('DELIVERED', 'FAILED')
                    AND delivery_status IN ('PENDING', 'FAILED')
                    AND dlr_state IS NOT NULL AND resolved_at IS NOT NULL))
);

CREATE INDEX dlr_message_created_at_idx
    ON sendium.dlr_message (created_at);

CREATE INDEX dlr_message_http_due_idx
    ON sendium.dlr_message (next_attempt_at)
    WHERE delivery_channel = 'HTTP' AND delivery_status = 'PENDING';

CREATE INDEX dlr_message_smpp_replay_idx
    ON sendium.dlr_message (system_id, resolved_at)
    WHERE delivery_channel = 'SMPP' AND delivery_status = 'PENDING';

CREATE TABLE sendium.provider_correlation (
    provider_name TEXT NOT NULL,
    provider_message_id TEXT NOT NULL,
    gateway_message_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (provider_name, provider_message_id),
    CONSTRAINT provider_correlation_provider_name_not_blank
        CHECK (provider_name !~ '^[[:space:]]*$'),
    CONSTRAINT provider_correlation_provider_message_id_not_blank
        CHECK (provider_message_id !~ '^[[:space:]]*$'),
    CONSTRAINT provider_correlation_message_fk
        FOREIGN KEY (gateway_message_id)
        REFERENCES sendium.dlr_message (gateway_message_id)
        ON DELETE CASCADE
);

CREATE INDEX provider_correlation_created_at_idx
    ON sendium.provider_correlation (created_at);

CREATE INDEX provider_correlation_gateway_message_idx
    ON sendium.provider_correlation (gateway_message_id);
