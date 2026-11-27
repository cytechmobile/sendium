ALTER TABLE sendium.message_execution
    ADD COLUMN status TEXT NOT NULL DEFAULT 'READY' CHECK (status IN ('READY', 'SELECTED')),
    ADD COLUMN selected_snapshot BYTEA,
    ADD CONSTRAINT message_execution_selected_check CHECK (
        (status = 'READY' AND selected_snapshot IS NULL) OR
        (status = 'SELECTED' AND selected_snapshot IS NOT NULL AND octet_length(selected_snapshot) > 0)
    );

DROP INDEX sendium.message_execution_ready_idx;
CREATE INDEX message_execution_ready_idx
    ON sendium.message_execution (priority, eligible_at, sequence)
    WHERE status = 'READY' AND claim_owner IS NULL;

CREATE INDEX message_execution_selected_idx
    ON sendium.message_execution (priority DESC, sequence)
    WHERE status = 'SELECTED' AND claim_owner IS NULL;
