package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStorageException;

import java.util.List;
import java.util.Objects;

/**
 * PostgreSQL-only admission capability, not a bulk contract for other storage backends.
 * The caller owns collection/lifecycle; this synchronous operation never acknowledges before commit.
 */
public final class PostgresqlAdmissionBatch {
    public static final int MAX_SIZE = 100;

    private PostgresqlAdmissionBatch() {
    }

    /**
     * Returns outcomes in input order after commit. A database/commit failure throws instead of returning
     * any outcomes, including when a lost response leaves the commit uncertain. Never blindly retry that failure.
     * Messages must not be mutated during this call; retained envelopes are independent snapshots.
     */
    public static List<Outcome> admit(PostgresqlPendingMessageStore pending, List<Request> requests) {
        Objects.requireNonNull(pending, "pending");
        Objects.requireNonNull(requests, "requests");
        if (requests.isEmpty() || requests.size() > MAX_SIZE) {
            throw new IllegalArgumentException("pendingAdmission|error|reason:invalidBatchSize");
        }
        return pending.admitBatch(List.copyOf(requests));
    }

    public record Request(SourceId source, StandardMessage message, boolean held) {
        public Request {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(message, "message");
        }
    }

    /** A null failure denotes committed acceptance, including an idempotent duplicate. */
    public record Outcome(SourceId source, OutboundStorageException failure) {
        public Outcome {
            Objects.requireNonNull(source, "source");
        }
    }
}
