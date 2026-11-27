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

-- Bounded source-only recipe. All accepted occurrences, including duplicates, remain in the
-- execution/source relation; never copy assembled payloads or an unbounded duplicate list here.
ALTER TABLE sendium.message_execution
    ADD COLUMN original_sources UUID[],
    ADD COLUMN assembled BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT message_execution_recipe_check CHECK (
        (original_sources IS NULL AND NOT assembled) OR
        (original_sources IS NOT NULL AND array_ndims(original_sources) = 1
            AND cardinality(original_sources) BETWEEN 1 AND 255
            AND (assembled OR cardinality(original_sources) = 1)
            AND array_position(original_sources, NULL) IS NULL)
    );
