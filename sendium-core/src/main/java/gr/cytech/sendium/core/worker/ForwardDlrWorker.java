package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.smpp.server.SmppServerWorker;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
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

@Dependent
@WorkerType("forwarddlr")
public class ForwardDlrWorker extends AbstractOutWorker<StandardMessage> {
    private static final Logger logger = LoggerFactory.getLogger(ForwardDlrWorker.class);
    private static final int MAX_ATTEMPTS = 10;
    private static final int DLR_SMSC_REJECTED = 16;

    private final OutgoingWorkerManager workers;
    private final HttpClient httpClient;
    private final Counter httpSuccesses;
    private final Counter httpFailures;
    private final Counter unboundDrops;
    private final Counter failedReoffers;

    @Inject
    public ForwardDlrWorker(OutgoingWorkerManager workers, MeterRegistry metrics) {
        this(workers, metrics, ForwardDlrService.newHttpClient());
    }

    ForwardDlrWorker(OutgoingWorkerManager workers, MeterRegistry metrics, HttpClient httpClient) {
        this.workers = workers;
        this.httpClient = httpClient;
        httpSuccesses = metrics.counter("sendium.dlr.return.attempts", "channel", "http", "result", "success");
        httpFailures = metrics.counter("sendium.dlr.return.attempts", "channel", "http", "result", "failure");
        unboundDrops = metrics.counter("sendium.dlr.forward.dropped", "reason", "smpp_unbound");
        failedReoffers = metrics.counter("sendium.dlr.forward.dropped", "reason", "accepted_offer_failed");
    }

    @Override
    public String getType() {
        return "forwarddlr";
    }

    @PreDestroy
    void closeHttpClient() {
        httpClient.close();
    }

    @Override
    public StandardMessage doMessage(int threadIndex, StandardMessage message) {
        if (!(message instanceof ClientDlr receipt) || receipt.dlrReturnMetadata == null) {
            logger.warn("forwardDlr|error|sourceId:{}|reason:unexpectedMessage", MessageTrace.value(message.serial));
            return null;
        }
        if (receipt.dlrReturnMetadata.channel() == DlrReturnMetadata.DeliveryChannel.HTTP) {
            forwardHttp(receipt);
        } else {
            forwardSmpp(receipt);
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
        logger.warn("forwardDlr|dropped|sourceId:{}|reason:smppClientUnbound", MessageTrace.value(receipt.serial));
    }

    private void forwardHttp(ClientDlr receipt) {
        var metadata = receipt.dlrReturnMetadata;
        var status = DlrService.mapDlrState(receipt.state);
        int eventType = receipt.providerRejected ? DLR_SMSC_REJECTED : ForwardDlrService.mapToKannelType(status);
        if (metadata.httpCallbackFormat() == DlrReturnMetadata.HttpCallbackFormat.KANNEL_GET &&
                (metadata.dlrMask() & eventType) == 0) {
            return;
        }
        var state = new MessageState(receipt.serial, metadata.accountId(), metadata.systemId(),
                metadata.sourceAddress(), metadata.destinationAddress(), metadata.forwardDlrUrl());
        state.setHttpCallbackFormat(metadata.httpCallbackFormat());
        state.setStatus(status);
        state.setProviderMessageId(receipt.extrid);
        state.setErrorCode(receipt.errcode);
        HttpRequest request;
        try {
            request = ForwardDlrService.buildRequest(state, eventType);
        } catch (IllegalArgumentException failure) {
            logger.warn("dlrCallback|error|sourceId:{}|reason:invalidUri", MessageTrace.value(receipt.serial));
            return;
        }

        if (receipt.forwardingAttempts >= MAX_ATTEMPTS) {
            return;
        }
        int attempt = ++receipt.forwardingAttempts;
        try {
            int statusCode = httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (statusCode >= 200 && statusCode < 300) {
                httpSuccesses.increment();
                return;
            }
            retryHttp(receipt, attempt, "httpFailure");
        } catch (IOException failure) {
            retryHttp(receipt, attempt, "transportFailure");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            httpFailures.increment();
            logger.warn("dlrCallback|error|sourceId:{}|attempt:{}|reason:interrupted",
                    MessageTrace.value(receipt.serial), attempt);
        }
    }

    private void retryHttp(ClientDlr receipt, int attempt, String reason) {
        httpFailures.increment();
        String sourceId = MessageTrace.value(receipt.serial);
        if (attempt >= MAX_ATTEMPTS) {
            logger.warn("dlrCallback|error|sourceId:{}|attempt:{}|reason:attemptsExhausted", sourceId, attempt);
            return;
        }
        try {
            if (acceptedQueue().offer(receipt)) {
                logger.warn("dlrCallback|retry|sourceId:{}|attempt:{}|reason:{}", sourceId, attempt, reason);
                return;
            }
        } catch (RuntimeException failure) {
            logger.warn("dlrCallback|error|sourceId:{}|attempt:{}|reason:acceptedQueueUnavailable|failureType:{}",
                    sourceId, attempt, failure.getClass().getSimpleName());
            failedReoffers.increment();
            return;
        }
        failedReoffers.increment();
        logger.warn("dlrCallback|error|sourceId:{}|attempt:{}|reason:acceptedQueueRejected", sourceId, attempt);
    }
}
