package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStorageException;

import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;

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
        return admit(pending, requests, (index, request) -> { });
    }

    /**
     * The acceptance hook runs in input order for members that pass storage validation, including
     * idempotent duplicates, before persistence. It may reject a member with a typed storage exception.
     * It must not block or call back into storage. The coordinator owns reservation rollback/recovery.
     */
    public static List<Outcome> admit(PostgresqlPendingMessageStore pending, List<Request> requests,
                                      BiConsumer<Integer, Request> beforeAcceptance) {
        Objects.requireNonNull(pending, "pending");
        Objects.requireNonNull(requests, "requests");
        Objects.requireNonNull(beforeAcceptance, "beforeAcceptance");
        if (requests.isEmpty() || requests.size() > MAX_SIZE) {
            throw new IllegalArgumentException("pendingAdmission|error|reason:invalidBatchSize");
        }
        return pending.admitBatch(List.copyOf(requests), beforeAcceptance);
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
