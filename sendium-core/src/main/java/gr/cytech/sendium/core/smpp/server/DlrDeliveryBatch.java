package gr.cytech.sendium.core.smpp.server;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.util.ApplicationLog;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.Set;

import static gr.cytech.sendium.util.ApplicationLog.field;

public final class DlrDeliveryBatch<M extends StandardMessage> {
    public static final String COMPLETION_STORAGE_ERROR = "completion_storage_error";
    private static final Logger logger = LoggerFactory.getLogger(DlrDeliveryBatch.class);
    private static final Set<String> FAILURE_RESULTS = Set.of(
            COMPLETION_STORAGE_ERROR,
            "enqueue_failed",
            "generic_nack",
            "non_ok_response",
            "send_failed",
            "session_closed",
            "timeout",
            "wrong_response");

    private final M message;
    private final int attempt;
    private final Set<Integer> expectedParts;
    private final Set<Integer> successfulParts = new HashSet<>();
    private final SmppServerMessageStore<M> messageStore;
    private final SmppServerSessionHandler<?> owner;
    private boolean active = true;
    private boolean sending;
    private final Counter successfulReturns;
    private final Counter failedReturns;

    public DlrDeliveryBatch(M message, int attempt, Set<Integer> expectedParts,
                             SmppServerMessageStore<M> messageStore, SmppServerSessionHandler<?> owner) {
        this(message, attempt, expectedParts, messageStore, owner, null);
    }

    public DlrDeliveryBatch(M message, int attempt, Set<Integer> expectedParts,
                             SmppServerMessageStore<M> messageStore, SmppServerSessionHandler<?> owner, MeterRegistry metrics) {
        if (message == null || message.serial == null || message.serial.isBlank()) {
            throw new IllegalArgumentException("DLR batch requires a gateway message ID");
        }
        if (expectedParts == null || expectedParts.isEmpty()) {
            throw new IllegalArgumentException("DLR batch requires at least one part");
        }
        this.message = message;
        this.attempt = attempt;
        this.expectedParts = Set.copyOf(expectedParts);
        this.messageStore = messageStore;
        this.owner = owner;
        successfulReturns = metrics == null ? null : metrics.counter(
                "sendium.dlr.return.attempts", "channel", "smpp", "result", "success");
        failedReturns = metrics == null ? null : metrics.counter(
                "sendium.dlr.return.attempts", "channel", "smpp", "result", "failure");
    }

    /** The send boundary, not generation/queueing, establishes an actual return attempt. */
    public synchronized boolean beginSend() {
        if (!active) {
            return false;
        }
        sending = true;
        return true;
    }

    public synchronized boolean isActive() {
        return active;
    }

    public int getAttempt() {
        return attempt;
    }

    public String getGatewayMessageId() {
        return message.serial;
    }

    public M getMessage() {
        return message;
    }

    public void partSucceeded(int partOrdinal) {
        boolean complete = false;
        synchronized (this) {
            if (!active || !expectedParts.contains(partOrdinal) || !successfulParts.add(partOrdinal)) {
                return;
            }
            if (successfulParts.size() == expectedParts.size()) {
                active = false;
                complete = true;
                if (sending && successfulReturns != null) {
                    successfulReturns.increment();
                }
            }
        }
        if (complete) {
            completeDelivery();
        }
    }

    public void fail(String result) {
        synchronized (this) {
            if (!active) {
                return;
            }
            active = false;
            if (sending && failedReturns != null) {
                failedReturns.increment();
            }
        }
        release(normalizeResult(result));
        unregister();
    }

    private void completeDelivery() {
        if (messageStore == null) {
            unregister();
            return;
        }
        boolean completed = false;
        try {
            completed = messageStore.completeDlrDeliveryAttempt(message, attempt);
        } catch (RuntimeException e) {
            ApplicationLog.write(logger.atError().setCause(e), "completeSmppDlrDelivery", ApplicationLog.Status.ERROR,
                    field("gatewayMsgId", message.serial), field("attempt", attempt), field("reason", "storageError"));
        }
        if (completed) {
            ApplicationLog.write(logger.atInfo(), "completeSmppDlrDelivery", ApplicationLog.Status.SUCCESS,
                    field("gatewayMsgId", message.serial), field("attempt", attempt));
        } else {
            release(COMPLETION_STORAGE_ERROR);
        }
        unregister();
    }

    private void release(String result) {
        if (messageStore == null) {
            ApplicationLog.write(logger.atWarn(), "deliverToClient", ApplicationLog.Status.ERROR,
                    field("gatewayMsgId", message.serial), field("reason", result));
            return;
        }
        try {
            if (!messageStore.releaseDlrDeliveryAttempt(message, attempt, result)) {
                ApplicationLog.write(logger.atError(), "releaseSmppDlrAttempt", ApplicationLog.Status.ERROR,
                        field("gatewayMsgId", message.serial), field("attempt", attempt), field("result", result),
                        field("reason", "notApplied"));
            } else {
                ApplicationLog.write(logger.atWarn(), "smppDlrDeliveryAttempt", ApplicationLog.Status.ERROR,
                        field("gatewayMsgId", message.serial), field("attempt", attempt), field("result", result));
            }
        } catch (RuntimeException e) {
            ApplicationLog.write(logger.atError().setCause(e), "releaseSmppDlrAttempt", ApplicationLog.Status.ERROR,
                    field("gatewayMsgId", message.serial), field("attempt", attempt), field("result", result));
        }
    }

    private void unregister() {
        if (owner != null) {
            owner.unregisterDlrBatch(this);
        }
    }

    private String normalizeResult(String result) {
        return FAILURE_RESULTS.contains(result) ? result : "send_failed";
    }
}
