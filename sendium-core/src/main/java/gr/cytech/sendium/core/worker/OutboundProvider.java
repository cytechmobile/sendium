package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.StandardMessage;

import java.util.concurrent.CompletionStage;

/** Transport-neutral execution boundary for lifecycle-owned outbound work. */
public interface OutboundProvider<M extends StandardMessage> {
    /** Applies worker preparation and reports completion of the request and its required handoffs. */
    CompletionStage<Void> submitPrepared(M message, Retry<M> retry, boolean retryAttempt) throws Exception;

    @FunctionalInterface
    interface Retry<M extends StandardMessage> {
        CompletionStage<Void> retry(M message, boolean router);
    }
}
