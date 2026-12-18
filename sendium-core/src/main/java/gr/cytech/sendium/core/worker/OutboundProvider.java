package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.util.MessageTrace;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Transport-neutral execution boundary for lifecycle-owned outbound work. */
public interface OutboundProvider<M extends StandardMessage> {
    /** Applies worker preparation and reports completion of the request and its required handoffs. */
    CompletionStage<Void> submitPrepared(M message, Retry<M> retry, boolean retryAttempt) throws Exception;

    /** Runs a part polled from a worker queue and returns provider retries to Accepted. */
    default CompletionStage<Void> submitFromAccepted(M message, Queue<M> accepted) throws Exception {
        String sourceId = message.serial;
        return submitPrepared(message, (payload, ignored) -> {
            payload.serial = sourceId;
            if (accepted.offer(payload)) {
                return CompletableFuture.completedFuture(null);
            }
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "outboundRetry|error|reason:acceptedQueueRejected|sourceId:" + MessageTrace.value(sourceId)));
        }, message.rtxCnt > 0);
    }

    @FunctionalInterface
    interface Retry<M extends StandardMessage> {
        CompletionStage<Void> retry(M message, boolean router);
    }
}
