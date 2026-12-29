package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.conf.SendiumConfigurationProvider;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.dlr.DlrService;
import gr.cytech.sendium.core.dlr.ForwardDlrService;
import gr.cytech.sendium.core.dlr.MessageState;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.smpp.server.SmppServerWorker;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.MessageTrace;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.function.Supplier;

import static gr.cytech.sendium.util.ApplicationLog.field;

@Dependent
@WorkerType("forward")
public class ForwardWorker extends AbstractOutWorker<StandardMessage> {
    private static final Logger logger = LoggerFactory.getLogger(ForwardWorker.class);
    private static final int DEFAULT_MAX_HTTP_ATTEMPTS = 10;
    private static final int DLR_SMSC_REJECTED = 16;

    private final OutgoingWorkerManager workers;
    private final HttpClient httpClient;
    private final ForwardMoService moService;
    private final Counter httpSuccesses;
    private final Counter httpFailures;
    private final Counter unboundDrops;
    private final Counter failedReoffers;
    private final Counter moSuccesses;
    private final Counter moFailures;
    private final Counter missingMoCallbackDrops;
    private final Counter failedMoReoffers;
    private int maxHttpAttempts = DEFAULT_MAX_HTTP_ATTEMPTS;

    @Inject
    public ForwardWorker(OutgoingWorkerManager workers, MeterRegistry metrics, ForwardMoService moService) {
        this(workers, metrics, moService, ForwardDlrService.newHttpClient());
    }

    ForwardWorker(OutgoingWorkerManager workers, MeterRegistry metrics, ForwardMoService moService, HttpClient httpClient) {
        this.workers = workers;
        this.moService = moService;
        this.httpClient = httpClient;
        httpSuccesses = metrics.counter("sendium.dlr.return.attempts", "channel", "http", "result", "success");
        httpFailures = metrics.counter("sendium.dlr.return.attempts", "channel", "http", "result", "failure");
        unboundDrops = metrics.counter("sendium.dlr.forward.dropped", "reason", "smpp_unbound");
        failedReoffers = metrics.counter("sendium.dlr.forward.dropped", "reason", "accepted_offer_failed");
        moSuccesses = metrics.counter("sendium.mo.return.attempts", "channel", "http", "result", "success");
        moFailures = metrics.counter("sendium.mo.return.attempts", "channel", "http", "result", "failure");
        missingMoCallbackDrops = metrics.counter("sendium.mo.forward.dropped", "reason", "missing_callback");
        failedMoReoffers = metrics.counter("sendium.mo.forward.dropped", "reason", "accepted_offer_failed");
    }

    @Override
    public String getType() {
        return "forward";
    }

    @Override
    public void setupInstance(SendiumConfigurationProvider configuration, String name, Queue<StandardMessage> router) {
        super.setupInstance(configuration, name, router);
        String setting = getParamPrefix() + ".http.max-attempts";
        String value = configuration.getPrpt(setting, Integer.toString(DEFAULT_MAX_HTTP_ATTEMPTS));
        int attempts;
        try {
            attempts = Integer.parseInt(value);
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("forwardWorker|error|setting:" + MessageTrace.value(setting) +
                    "|reason:expectedPositiveInteger");
        }
        if (attempts <= 0) {
            throw new IllegalArgumentException("forwardWorker|error|setting:" + MessageTrace.value(setting) +
                    "|reason:expectedPositiveInteger");
        }
        maxHttpAttempts = attempts;
    }

    @PreDestroy
    void closeHttpClient() {
        httpClient.close();
    }

    @Override
    public StandardMessage doMessage(int threadIndex, StandardMessage message) {
        switch (message) {
            case ClientDlr receipt when receipt.dlrReturnMetadata != null -> {
                if (receipt.dlrReturnMetadata.channel() == DlrReturnMetadata.DeliveryChannel.HTTP) {
                    forwardHttp(receipt, () -> buildDlrRequest(receipt), httpSuccesses, httpFailures, failedReoffers);
                } else {
                    forwardSmpp(receipt);
                }
            }
            case ClientMo mo -> {
                if (mo.callbackUrl != null && !mo.callbackUrl.isBlank()) {
                    forwardHttp(mo, () -> buildMoRequest(mo), moSuccesses, moFailures, failedMoReoffers);
                } else {
                    missingMoCallbackDrops.increment();
                    ApplicationLog.write(logger.atWarn(), "forwardMessage", MessageTrace.Status.DROPPED,
                            field("sourceId", mo.serial), field("reason", "missingMoCallback"));
                }
            }
            default -> ApplicationLog.write(logger.atWarn(), "forwardMessage", ApplicationLog.Status.ERROR,
                    field("sourceId", message.serial), field("reason", "unexpectedMessage"));
        }
        return null;
    }

    private void forwardSmpp(ClientDlr receipt) {
        for (var worker : workers.getWorkersCopy()) {
            if (worker instanceof SmppServerWorker<?> server && server.forwardAcceptedDlr(receipt)) {
                return;
            }
        }
        unboundDrops.increment();
        ApplicationLog.write(logger.atWarn(), "forwardMessage", MessageTrace.Status.DROPPED,
                field("sourceId", receipt.serial), field("reason", "smppClientUnbound"));
    }

    private HttpRequest buildDlrRequest(ClientDlr receipt) {
        var metadata = receipt.dlrReturnMetadata;
        var status = DlrService.mapDlrState(receipt.state);
        int eventType = receipt.providerRejected ? DLR_SMSC_REJECTED : ForwardDlrService.mapToKannelType(status);
        if (metadata.httpCallbackFormat() == DlrReturnMetadata.HttpCallbackFormat.KANNEL_GET &&
                (metadata.dlrMask() & eventType) == 0) {
            return null;
        }
        var state = new MessageState(receipt.serial, metadata.accountId(), metadata.systemId(),
                metadata.sourceAddress(), metadata.destinationAddress(), metadata.forwardDlrUrl());
        state.setHttpCallbackFormat(metadata.httpCallbackFormat());
        state.setStatus(status);
        state.setProviderMessageId(receipt.extrid);
        state.setErrorCode(receipt.errcode);
        return ForwardDlrService.buildRequest(state, eventType);
    }

    private HttpRequest buildMoRequest(ClientMo mo) {
        var context = new ForwardMoService.MoContext(mo.from, mo.to, mo.body, mo.timestamp, mo.ingateway, mo.message_center, mo.dcs);
        return moService.buildRequest(moService.buildForwardUrl(mo.callbackUrl, context), context, mo.callbackFormat);
    }

    private void forwardHttp(ForwardWork work, Supplier<HttpRequest> buildRequest, Counter successes,
                             Counter failures, Counter reofferFailures) {
        if (work.forwardingAttempts >= maxHttpAttempts) {
            return;
        }
        HttpRequest request;
        try {
            request = buildRequest.get();
        } catch (IllegalArgumentException failure) {
            ApplicationLog.write(logger.atWarn(), "forwardCallback", ApplicationLog.Status.ERROR,
                    field("sourceId", work.serial), field("reason", "invalidUri"));
            return;
        }
        if (request == null) {
            return;
        }
        int attempt = ++work.forwardingAttempts;
        try {
            int statusCode = httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (statusCode >= 200 && statusCode < 300) {
                successes.increment();
                return;
            }
            failures.increment();
            retryHttp(work, attempt, "httpFailure", reofferFailures);
        } catch (IOException failure) {
            failures.increment();
            retryHttp(work, attempt, "transportFailure", reofferFailures);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            failures.increment();
            ApplicationLog.write(logger.atWarn(), "forwardCallback", ApplicationLog.Status.ERROR,
                    field("sourceId", work.serial), field("attempt", attempt), field("reason", "interrupted"));
        }
    }

    private void retryHttp(ForwardWork work, int attempt, String reason, Counter reofferFailures) {
        var sourceId = field("sourceId", work.serial);
        var attemptField = field("attempt", attempt);
        if (attempt >= maxHttpAttempts) {
            ApplicationLog.write(logger.atWarn(), "forwardCallback", ApplicationLog.Status.ERROR,
                    sourceId, attemptField, field("reason", "attemptsExhausted"));
            return;
        }
        try {
            if (acceptedQueue().enqueue(work, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)) {
                ApplicationLog.write(logger.atWarn(), "forwardCallback", MessageTrace.Status.RETRY,
                        sourceId, attemptField, field("reason", reason));
                return;
            }
        } catch (RuntimeException failure) {
            ApplicationLog.write(logger.atWarn(), "forwardCallback", ApplicationLog.Status.ERROR,
                    sourceId, attemptField, field("reason", "acceptedQueueUnavailable"),
                    field("failureType", failure.getClass().getSimpleName()));
            reofferFailures.increment();
            return;
        }
        reofferFailures.increment();
        ApplicationLog.write(logger.atWarn(), "forwardCallback", ApplicationLog.Status.ERROR,
                sourceId, attemptField, field("reason", "acceptedQueueRejected"));
    }
}
