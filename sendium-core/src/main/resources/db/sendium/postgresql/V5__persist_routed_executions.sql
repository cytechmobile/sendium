ALTER TABLE sendium.message_execution
    DROP CONSTRAINT message_execution_status_check,
    DROP CONSTRAINT message_execution_selected_check,
    ADD COLUMN work_id UUID UNIQUE,
    ADD COLUMN destination TEXT,
    ADD COLUMN routed_snapshot BYTEA,
    ADD COLUMN cleanup_sources UUID[],
    ADD CONSTRAINT message_execution_status_check CHECK (status IN ('READY', 'SELECTED', 'ROUTED', 'TERMINAL', 'CLEANED')),
    ADD CONSTRAINT message_execution_selected_check CHECK (
        (status = 'READY' AND selected_snapshot IS NULL) OR
        (status = 'SELECTED' AND selected_snapshot IS NOT NULL AND octet_length(selected_snapshot) > 0) OR
        (status IN ('ROUTED', 'TERMINAL', 'CLEANED') AND
            (selected_snapshot IS NULL OR octet_length(selected_snapshot) > 0))
    ),
    ADD CONSTRAINT message_execution_routed_check CHECK (
        (status IN ('READY', 'SELECTED') AND work_id IS NULL AND destination IS NULL AND routed_snapshot IS NULL) OR
        (status IN ('ROUTED', 'TERMINAL', 'CLEANED') AND work_id IS NOT NULL AND
            destination IS NOT NULL AND length(btrim(destination)) > 0 AND
            routed_snapshot IS NOT NULL AND octet_length(routed_snapshot) > 0)
    ),
    ADD CONSTRAINT message_execution_cleanup_check CHECK (
        (status = 'CLEANED' AND cleanup_sources IS NOT NULL AND cardinality(cleanup_sources) > 0 AND
            array_position(cleanup_sources, NULL) IS NULL) OR
        (status <> 'CLEANED' AND cleanup_sources IS NULL)
    );

CREATE INDEX message_execution_routed_idx
    ON sendium.message_execution (destination, sequence)
    WHERE status = 'ROUTED' AND claim_owner IS NULL;

-- Java UUID cursor ordering, also used by accepted-source recovery.
ALTER TABLE sendium.message_execution
    ADD COLUMN work_msb BIGINT GENERATED ALWAYS AS
        ((('x' || substr(replace(work_id::text, '-', ''), 1, 16))::bit(64))::bigint) STORED,
    ADD COLUMN work_lsb BIGINT GENERATED ALWAYS AS
        ((('x' || substr(replace(work_id::text, '-', ''), 17, 16))::bit(64))::bigint) STORED;

CREATE INDEX message_execution_terminal_idx
    ON sendium.message_execution (work_msb, work_lsb)
    WHERE status IN ('TERMINAL', 'CLEANED');

CREATE INDEX message_execution_cleanup_sources_idx
    ON sendium.message_execution USING GIN (cleanup_sources)
    WHERE status = 'CLEANED';
