CREATE SCHEMA IF NOT EXISTS sendium_outbound;

CREATE TABLE sendium_outbound.accepted_queue (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    priority INTEGER NOT NULL,
    payload JSONB NOT NULL
);

CREATE TABLE sendium_outbound.provider_correlation (
    provider_name TEXT NOT NULL CHECK (provider_name !~ '^[[:space:]]*$'),
    provider_message_id TEXT NOT NULL CHECK (provider_message_id !~ '^[[:space:]]*$'),
    source_id UUID NOT NULL,
    accepted_at TIMESTAMPTZ NOT NULL,
    return_metadata JSONB NOT NULL,
    PRIMARY KEY (provider_name, provider_message_id)
);

CREATE INDEX provider_correlation_accepted_at_idx
    ON sendium_outbound.provider_correlation (accepted_at);
