package gr.cytech.sendium.core.smpp.client;

import gr.cytech.sendium.core.message.StandardMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/** Tracks provider requests and their replacement attempts without admitting additional sources. */
public final class CoordinatedSmppSubmission<M extends StandardMessage> {
    private final List<Part<M>> parts = new ArrayList<>();
    private final boolean completeOnHandoffFailure;
    private CompletionStage<Void> completion;

    public CoordinatedSmppSubmission() {
        this(false);
    }

    CoordinatedSmppSubmission(boolean completeOnHandoffFailure) {
        this.completeOnHandoffFailure = completeOnHandoffFailure;
    }

    Part<M> add(M message) {
        if (completion != null) {
            throw new IllegalStateException("Provider request registration is already sealed");
        }
        Part<M> part = new Part<>(message, completeOnHandoffFailure);
        parts.add(part);
        return part;
    }

    CompletionStage<Void> seal() {
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("Provider submission must contain a request");
        }
        completion = CompletableFuture.allOf(parts.stream().map(part -> part.completed)
                .toArray(CompletableFuture[]::new)).minimalCompletionStage();
        return completion;
    }

    /** Retries failed tracking or retry handoffs, never a successfully completed provider request. */
    public void retryPendingHandoffs() {
        parts.forEach(Part::retry);
    }

    public CompletionStage<Void> completion() {
        return Objects.requireNonNull(completion, "Submission has not been sealed");
    }

    public List<Throwable> handoffFailures() {
        return parts.stream().map(Part::failure).filter(Objects::nonNull).toList();
    }

    static final class Part<M extends StandardMessage> {
        final M message;
        private final boolean completeOnHandoffFailure;
        private final CompletableFuture<Void> completed = new CompletableFuture<>();
        private Supplier<CompletionStage<Void>> handoff;
        private boolean responding;
        private boolean active;
        private boolean terminal;
        private Throwable failure;
        private ProviderRequestMetrics.Attempt metricAttempt;

        Part(M message, boolean completeOnHandoffFailure) {
            this.message = Objects.requireNonNull(message, "message");
            this.completeOnHandoffFailure = completeOnHandoffFailure;
        }

        synchronized boolean claimResponse() {
            return claimResponse(null);
        }

        synchronized boolean claimResponse(ProviderRequestMetrics.Result result) {
            if (responding) {
                return false;
            }
            responding = true;
            if (metricAttempt != null) {
                metricAttempt.complete(Objects.requireNonNull(result, "request result"));
            }
            return true;
        }

        synchronized void startMetrics(ProviderRequestMetrics metrics, String provider, boolean retry) {
            if (metrics != null) {
                metricAttempt = metrics.start(provider, retry);
            }
        }

        CompletionStage<Void> completion() {
            return completed.minimalCompletionStage();
        }

        void finish(Supplier<CompletionStage<Void>> operation) {
            synchronized (this) {
                handoff = Objects.requireNonNull(operation, "operation");
            }
            retry();
        }

        void retry() {
            Supplier<CompletionStage<Void>> operation;
            synchronized (this) {
                if (handoff == null || active || terminal) {
                    return;
                }
                active = true;
                failure = null;
                operation = handoff;
            }
            try {
                Objects.requireNonNull(operation.get(), "handoff stage").whenComplete((ignored, error) -> finishHandoff(error));
            } catch (RuntimeException error) {
                finishHandoff(error);
            }
        }

        private void finishHandoff(Throwable error) {
            synchronized (this) {
                active = false;
                failure = error;
                terminal = error == null || completeOnHandoffFailure;
                if (terminal) {
                    handoff = null;
                }
            }
            if (error == null) {
                completed.complete(null);
            } else if (completeOnHandoffFailure) {
                completed.completeExceptionally(error);
            }
        }

        synchronized Throwable failure() {
            return failure;
        }
    }
}
