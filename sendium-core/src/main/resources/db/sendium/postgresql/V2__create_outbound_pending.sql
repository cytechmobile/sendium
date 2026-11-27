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

-- A key is allocated before selection, but READY ownership alone is not a committed selection.
-- Later migrations add selected/routed facts; no extra public execution identity is introduced.
CREATE TABLE sendium.message_execution (
    selection_id UUID PRIMARY KEY,
    priority SMALLINT NOT NULL CHECK (priority BETWEEN 1 AND 3),
    eligible_at TIMESTAMPTZ NOT NULL,
    sequence BIGINT GENERATED ALWAYS AS IDENTITY,
    -- This is a volatile scheduling claim. A new exclusive owner clears it on recovery.
    claim_owner UUID
);

CREATE INDEX message_execution_ready_idx
    ON sendium.message_execution (priority, eligible_at, sequence)
    WHERE claim_owner IS NULL;

CREATE TABLE sendium.message_execution_source (
    selection_id UUID NOT NULL REFERENCES sendium.message_execution (selection_id) ON DELETE CASCADE,
    source_id UUID NOT NULL UNIQUE REFERENCES sendium.message_source (source_id),
    PRIMARY KEY (selection_id, source_id)
);
