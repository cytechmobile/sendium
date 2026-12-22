package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.conf.SendiumConfigurationProvider;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.smpp.client.ProviderRequestMetrics;
import gr.cytech.sendium.external.filter.FilterException;
import gr.cytech.sendium.external.filter.FilterStatusCodes;
import gr.cytech.sendium.util.ApplicationLog;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;

import java.io.IOException;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import static gr.cytech.sendium.util.ApplicationLog.field;

/** Explicitly configured test destination. Never connects to a provider or transmits an SMS. */
@Dependent
@WorkerType("simulator")
public class SimulatorWorker extends AbstractOutWorker<StandardMessage> implements OutboundProvider<StandardMessage> {
    @Inject
    ProviderRequestMetrics providerMetrics;

    private final String[][] parameters = {{"outcome", "delivered"}, {"generateDlrs", "true"}};
    private volatile Settings settings = new Settings(Outcome.DELIVERED, true);

    @Override
    public String getType() {
        return "simulator";
    }

    @Override
    public void setupInstance(SendiumConfigurationProvider configuration, String name, Queue<StandardMessage> router) {
        super.setupInstance(configuration, name, router);
        prependInstanceName(parameters);
        configuration.loadDefaultParams(parameters);
        configure();
        ApplicationLog.write(logger.atWarn(), "configureSimulatorWorker", ApplicationLog.Status.SUCCESS,
                field("worker", getFullName()), field("outcome", settings.outcome()),
                field("generateDlrs", settings.generateDlrs()), field("reason", "noRealSmsDelivery"));
    }

    private void configure() {
        Outcome outcome;
        try {
            outcome = Outcome.valueOf(configurationProvider.getPrpt(parameters[0]).strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException failure) {
            throw new IllegalArgumentException("simulatorConfiguration|error|reason:invalidOutcome", failure);
        }
        String generate = configurationProvider.getPrpt(parameters[1]);
        if (!"true".equalsIgnoreCase(generate) && !"false".equalsIgnoreCase(generate)) {
            throw new IllegalArgumentException("simulatorConfiguration|error|reason:invalidGenerateDlrs");
        }
        settings = new Settings(outcome, Boolean.parseBoolean(generate));
    }

    @Override
    protected boolean myPropertyChange(String key, String value, String previous) {
        if (key.equals(parameters[0][0]) || key.equals(parameters[1][0])) {
            configure();
            return true;
        }
        return super.myPropertyChange(key, value, previous);
    }

    @Override
    public CompletionStage<Void> submitPrepared(StandardMessage message, Retry<StandardMessage> retry, boolean retryAttempt)
            throws Exception {
        requireRunning();
        applyRateLimit();
        requireRunning();
        message.outgateway = getFullName();
        String originalBody = doCharMap(message);
        try {
            checkBeforeDoMessageFilters(message);
            return simulate(message, retryAttempt, true);
        } catch (FilterException failure) {
            message.body = originalBody;
            if (failure.getStatusCode() == FilterStatusCodes.DROP) {
                return CompletableFuture.completedStage(null);
            }
            var replacement = (StandardMessage) Objects.requireNonNull(failure.getMessageObj(), "filter replacement");
            replacement.body = originalBody;
            return CompletableFuture.completedStage(null).thenCompose(ignored -> coordinatePreparationFailure(replacement,
                    failure.getStatusCode() != FilterStatusCodes.RETRY, retry::retry));
        } catch (Exception failure) {
            message.body = originalBody;
            throw failure;
        }
    }

    private void requireRunning() {
        if (!keepOnRunning || isPause()) {
            throw new IllegalStateException("simulatorSubmission|error|reason:stoppedOrPaused");
        }
    }

    /** Legacy worker-loop entry point; coordinated standalone dispatch uses submitPrepared instead. */
    @Override
    public StandardMessage doMessage(int threadIndex, StandardMessage message) throws IOException {
        try {
            simulate(message, false, false).whenComplete((ignored, failure) -> {
                if (failure != null) {
                    ApplicationLog.write(logger.atWarn().setCause(failure), "simulatorHandoff", ApplicationLog.Status.ERROR,
                            field("gatewayMsgId", message.serial), field("reason", "trackingFailure"));
                }
            }).toCompletableFuture().join();
            return null;
        } catch (RuntimeException failure) {
            throw new IOException("simulatorSubmission|error|reason:handoffFailed", failure);
        }
    }

    private CompletionStage<Void> simulate(StandardMessage message, boolean retryAttempt, boolean postFilters) {
        if (message.type == StandardMessage.MSG_DLR) {
            throw new IllegalArgumentException("simulatorSubmission|error|reason:notAnSms");
        }
        final Settings current = settings;
        // WHY: One logical provider request; no SMPP PDU segmentation or network protocol is simulated.
        String providerId = "sim-" + UUID.randomUUID();
        String hashed = getHashedMessageID(providerId);
        message.extrid = providerId;
        message.field1 = hashed;
        if (providerMetrics != null) {
            providerMetrics.start(getDlrProviderName(), retryAttempt).complete(ProviderRequestMetrics.Result.ACCEPTED);
        }
        boolean dlr = current.generateDlrs() && message.dlrReturnMetadata != null;
        return CompletableFuture.completedStage(null).thenCompose(ignored -> {
            if (!dlr) {
                return CompletableFuture.completedStage(null);
            }
            Outcome outcome = current.outcome();
            if (acceptedQueue() != null) {
                offerSimulatedReceipt(message, providerId, outcome);
                return CompletableFuture.completedStage(null);
            }
            return messageTracker.handoffProviderAccepted(hashed, message, providerId)
                    .thenCompose(result -> messageTracker.createAndEnqueueDlrAsync(message.msgId, providerId, hashed,
                            message.from, message.to, "", outcome.state, outcome.error, null));
        }).thenAccept(ignored -> {
            if (postFilters) {
                try {
                    onMessageSuccess(message);
                } catch (IOException failure) {
                    throw new java.util.concurrent.CompletionException(failure);
                }
            }
        });
    }

    private void offerSimulatedReceipt(StandardMessage message, String providerId, Outcome outcome) {
        var key = new ProviderCorrelationMap.Key(getDlrProviderName(), providerId);
        var raw = new RawProviderDlr(key, message.from, message.to, "", outcome.state, outcome.error, null);
        var correlation = new ProviderCorrelationMap.Correlation(message.serial, message.dlrReturnMetadata, Instant.now());
        try {
            if (acceptedQueue().enqueue(new ClientDlr(raw, correlation), Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)) {
                return;
            }
        } catch (RuntimeException failure) {
            ApplicationLog.write(logger.atWarn(), "simulatorReceipt", ApplicationLog.Status.ERROR,
                    field("sourceId", message.serial), field("reason", "acceptedQueueUnavailable"),
                    field("failureType", failure.getClass().getSimpleName()));
            return;
        }
        ApplicationLog.write(logger.atWarn(), "simulatorReceipt", ApplicationLog.Status.ERROR,
                field("sourceId", message.serial), field("reason", "acceptedQueueRejected"));
    }

    private record Settings(Outcome outcome, boolean generateDlrs) { }

    private enum Outcome {
        DELIVERED(StandardMessage.DLR_STAT_DELIVRD, StandardMessage.DLR_ERR_SUCCESS),
        FAILED(StandardMessage.DLR_STAT_FAILED, StandardMessage.DLR_ERR_SMS_FAILED),
        EXPIRED(StandardMessage.DLR_STAT_EXPIRED, StandardMessage.DLR_ERR_SMS_EXPIRED);

        private final int state;
        private final String error;

        Outcome(int state, int error) {
            this.state = state;
            this.error = Integer.toString(error);
        }
    }

}
