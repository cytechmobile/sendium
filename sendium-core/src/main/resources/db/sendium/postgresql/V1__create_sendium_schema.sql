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

CREATE TABLE sendium.message_source (
    source_id UUID PRIMARY KEY,
    -- PostgreSQL orders UUIDs unsigned; the public recovery cursor uses Java UUID.compareTo.
    source_msb BIGINT GENERATED ALWAYS AS
        ((('x' || substr(replace(source_id::text, '-', ''), 1, 16))::bit(64))::bigint) STORED,
    source_lsb BIGINT GENERATED ALWAYS AS
        ((('x' || substr(replace(source_id::text, '-', ''), 17, 16))::bit(64))::bigint) STORED,
    initially_held BOOLEAN NOT NULL,
    priority SMALLINT NOT NULL CHECK (priority BETWEEN 1 AND 3),
    accepted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    payload BYTEA NOT NULL CHECK (octet_length(payload) > 0)
);

CREATE INDEX message_source_recovery_idx
    ON sendium.message_source (source_msb, source_lsb);

CREATE TABLE sendium.message_execution (
    -- Allocated before selection; ACCEPTED ownership alone is not a committed selection.
    selection_id UUID PRIMARY KEY,
    priority SMALLINT NOT NULL CHECK (priority BETWEEN 1 AND 3),
    eligible_at TIMESTAMPTZ NOT NULL,
    sequence BIGINT GENERATED ALWAYS AS IDENTITY,
    -- Volatile scheduling claim, cleared by a new exclusive owner on recovery.
    claim_owner UUID,
    -- Bounded source-only recipe; complete ownership, including duplicates, stays relational.
    original_sources UUID[],
    assembled BOOLEAN NOT NULL DEFAULT FALSE,
    status TEXT NOT NULL DEFAULT 'ACCEPTED',
    selected_snapshot BYTEA,
    work_id UUID UNIQUE,
    destination TEXT,
    routed_snapshot BYTEA,
    cleanup_sources UUID[],
    work_msb BIGINT GENERATED ALWAYS AS
        ((('x' || substr(replace(work_id::text, '-', ''), 1, 16))::bit(64))::bigint) STORED,
    work_lsb BIGINT GENERATED ALWAYS AS
        ((('x' || substr(replace(work_id::text, '-', ''), 17, 16))::bit(64))::bigint) STORED,
    CONSTRAINT message_execution_recipe_check CHECK (
        (original_sources IS NULL AND NOT assembled) OR
        (original_sources IS NOT NULL AND array_ndims(original_sources) = 1
            AND cardinality(original_sources) BETWEEN 1 AND 255
            AND (assembled OR cardinality(original_sources) = 1)
            AND array_position(original_sources, NULL) IS NULL)
    ),
    CONSTRAINT message_execution_status_check
        CHECK (status IN ('ACCEPTED', 'SELECTED', 'DESTINATION_ASSIGNED', 'OUTBOUND_COMPLETE', 'SOURCES_REMOVED')),
    CONSTRAINT message_execution_selected_check CHECK (
        (status = 'ACCEPTED' AND selected_snapshot IS NULL) OR
        (status = 'SELECTED' AND selected_snapshot IS NOT NULL AND octet_length(selected_snapshot) > 0) OR
        (status IN ('DESTINATION_ASSIGNED', 'OUTBOUND_COMPLETE', 'SOURCES_REMOVED') AND
            (selected_snapshot IS NULL OR octet_length(selected_snapshot) > 0))
    ),
    CONSTRAINT message_execution_routed_check CHECK (
        (status IN ('ACCEPTED', 'SELECTED') AND work_id IS NULL AND destination IS NULL AND routed_snapshot IS NULL) OR
        (status IN ('DESTINATION_ASSIGNED', 'OUTBOUND_COMPLETE', 'SOURCES_REMOVED') AND work_id IS NOT NULL AND
            destination IS NOT NULL AND length(btrim(destination)) > 0 AND
            routed_snapshot IS NOT NULL AND octet_length(routed_snapshot) > 0)
    ),
    CONSTRAINT message_execution_cleanup_check CHECK (
        (status = 'SOURCES_REMOVED' AND cleanup_sources IS NOT NULL AND cardinality(cleanup_sources) > 0 AND
            array_position(cleanup_sources, NULL) IS NULL) OR
        (status <> 'SOURCES_REMOVED' AND cleanup_sources IS NULL)
    )
);

CREATE INDEX message_execution_ready_idx
    ON sendium.message_execution (priority, eligible_at, sequence)
    WHERE status = 'ACCEPTED' AND claim_owner IS NULL;
CREATE INDEX message_execution_selected_idx
    ON sendium.message_execution (priority DESC, sequence)
    WHERE status = 'SELECTED' AND claim_owner IS NULL;
CREATE INDEX message_execution_routed_idx
    ON sendium.message_execution (destination, sequence)
    WHERE status = 'DESTINATION_ASSIGNED' AND claim_owner IS NULL;
CREATE INDEX message_execution_terminal_idx
    ON sendium.message_execution (work_msb, work_lsb)
    WHERE status IN ('OUTBOUND_COMPLETE', 'SOURCES_REMOVED');
CREATE INDEX message_execution_cleanup_sources_idx
    ON sendium.message_execution USING GIN (cleanup_sources)
    WHERE status = 'SOURCES_REMOVED';

CREATE TABLE sendium.message_execution_source (
    selection_id UUID NOT NULL REFERENCES sendium.message_execution (selection_id) ON DELETE CASCADE,
    source_id UUID NOT NULL UNIQUE REFERENCES sendium.message_source (source_id),
    PRIMARY KEY (selection_id, source_id)
);

CREATE TABLE sendium.multipart_group (
    group_id UUID PRIMARY KEY,
    group_order BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    -- A bounded lookup hint, not identity: nullable key fields are compared exactly as well.
    key_hash BYTEA NOT NULL CHECK (octet_length(key_hash) = 32),
    account_id TEXT,
    system_id TEXT,
    sender TEXT,
    recipient TEXT,
    reference_bits SMALLINT NOT NULL CHECK (reference_bits IN (8, 16)),
    reference INTEGER NOT NULL CHECK (reference >= 0 AND
        ((reference_bits = 8 AND reference <= 255) OR (reference_bits = 16 AND reference <= 65535))),
    total SMALLINT NOT NULL CHECK (total BETWEEN 1 AND 255),
    normalized_udh TEXT NOT NULL,
    -- Epoch seconds plus nanos retain the exact Instant, including sub-microsecond deadlines.
    deadline_seconds BIGINT NOT NULL,
    deadline_nanos INTEGER NOT NULL CHECK (deadline_nanos BETWEEN 0 AND 999999999),
    closed BOOLEAN NOT NULL DEFAULT FALSE,
    due_seconds BIGINT,
    due_nanos INTEGER CHECK (due_nanos BETWEEN 0 AND 999999999),
    CHECK ((due_seconds IS NULL) = (due_nanos IS NULL))
);

CREATE INDEX multipart_group_matching_idx ON sendium.multipart_group (key_hash, group_order)
    WHERE NOT closed;
CREATE INDEX multipart_group_due_idx ON sendium.multipart_group (due_seconds, due_nanos, group_order)
    WHERE due_seconds IS NOT NULL;

CREATE TABLE sendium.multipart_member (
    source_id UUID PRIMARY KEY REFERENCES sendium.message_source (source_id) ON DELETE CASCADE,
    group_id UUID NOT NULL REFERENCES sendium.multipart_group (group_id),
    ordinal SMALLINT NOT NULL CHECK (ordinal BETWEEN 1 AND 255),
    original_source UUID NOT NULL,
    UNIQUE (group_id, source_id, ordinal),
    FOREIGN KEY (group_id, original_source, ordinal)
        REFERENCES sendium.multipart_member (group_id, source_id, ordinal) DEFERRABLE INITIALLY DEFERRED
);

CREATE UNIQUE INDEX multipart_member_original_idx ON sendium.multipart_member (group_id, ordinal)
    WHERE source_id = original_source;
CREATE INDEX multipart_member_group_idx ON sendium.multipart_member (group_id, source_id);
CREATE INDEX multipart_member_duplicates_idx ON sendium.multipart_member (original_source, source_id);
