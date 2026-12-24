package gr.cytech.sendium.core.worker;

import com.google.common.util.concurrent.Striped;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Correlation;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Key;
import gr.cytech.sendium.util.MessageTrace;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.locks.Lock;

/** Resolves terminal provider receipts without making client forwarding part of the correlation operation. */
@Dependent
@WorkerType("dlrcorrelator")
public class DlrCorrelator extends AbstractOutWorker<StandardMessage> {
    private static final Logger logger = LoggerFactory.getLogger(DlrCorrelator.class);
    private static final Striped<Lock> providerLocks = Striped.lock(64);

    private final ProviderCorrelationMap correlations;
    private final Counter missingMappings;
    private final Counter failedHandoffs;
    private final Counter mapErrors;

    @Inject
    public DlrCorrelator(ProviderCorrelationMap correlations, MeterRegistry metrics) {
        this.correlations = correlations;
        missingMappings = metrics.counter("sendium.dlr.correlator", "result", "missing_mapping");
        failedHandoffs = metrics.counter("sendium.dlr.correlator", "result", "handoff_failed");
        mapErrors = metrics.counter("sendium.dlr.correlator", "result", "map_error");
    }

    @Override
    public String getType() {
        return "dlrcorrelator";
    }

    @Override
    protected int defaultDequeueBatchSize() {
        return 20;
    }

    @Override
    protected int defaultThreadCount() {
        return 2;
    }

    @Override
    public StandardMessage doMessage(int threadIndex, StandardMessage message) {
        if (!(message instanceof RawProviderDlr receipt)) {
            logger.warn("dlrCorrelate|error|sourceId:{}|reason:unexpectedMessageType", MessageTrace.value(message.serial));
            return null;
        }
        if (!DlrService.isTerminalDlrState(receipt.state)) {
            return null;
        }

        Key key = receipt.providerKey();
        Lock lock = providerLocks.get(key);
        lock.lock();
        try {
            var mapping = correlations.find(key);
            if (mapping.isEmpty()) {
                missingMappings.increment();
                logger.warn("dlrCorrelate|unresolved|provider:{}|providerMessageId:{}|reason:missingMapping",
                        MessageTrace.value(key.providerName()), MessageTrace.value(key.providerMessageId()));
            } else {
                Correlation correlation = mapping.orElseThrow();
                try {
                    offerClientDlr(receipt, correlation);
                } finally {
                    correlations.remove(key, correlation);
                }
            }
        } catch (RuntimeException failure) {
            mapErrors.increment();
            logger.warn("dlrCorrelate|error|provider:{}|providerMessageId:{}|reason:mapError|failureType:{}",
                    MessageTrace.value(key.providerName()), MessageTrace.value(key.providerMessageId()),
                    failure.getClass().getSimpleName());
        } finally {
            lock.unlock();
        }
        return null;
    }

    private void offerClientDlr(RawProviderDlr receipt, Correlation correlation) {
        var accepted = acceptedQueue();
        try {
            if (accepted == null || !accepted.enqueue(new ClientDlr(receipt, correlation), Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)) {
                failedHandoffs.increment();
                logger.warn("dlrCorrelate|error|sourceId:{}|reason:acceptedQueueRejected", MessageTrace.value(correlation.sourceId()));
            }
        } catch (RuntimeException failure) {
            failedHandoffs.increment();
            logger.warn("dlrCorrelate|error|sourceId:{}|reason:acceptedQueueUnavailable|failureType:{}",
                    MessageTrace.value(correlation.sourceId()), failure.getClass().getSimpleName());
        }
    }
}
