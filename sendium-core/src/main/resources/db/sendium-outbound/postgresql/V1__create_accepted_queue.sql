CREATE SCHEMA IF NOT EXISTS sendium_outbound;

CREATE TABLE sendium_outbound.accepted_queue (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    priority INTEGER NOT NULL,
    payload JSONB NOT NULL
);
