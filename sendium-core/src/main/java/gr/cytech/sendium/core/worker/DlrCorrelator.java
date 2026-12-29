package gr.cytech.sendium.core.worker;

import com.google.common.util.concurrent.Striped;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.dlr.DlrService;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Correlation;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Key;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.MessageTrace;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.locks.Lock;

import static gr.cytech.sendium.util.ApplicationLog.field;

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
    public StandardMessage doMessage(int threadIndex, StandardMessage message) {
        if (!(message instanceof RawProviderDlr receipt)) {
            ApplicationLog.write(logger.atWarn(), "dlrCorrelate", ApplicationLog.Status.ERROR,
                    field("sourceId", message.serial), field("reason", "unexpectedMessageType"));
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
                ApplicationLog.write(logger.atWarn(), "dlrCorrelate", MessageTrace.Status.UNRESOLVED,
                        field("provider", key.providerName()), field("providerMessageId", key.providerMessageId()),
                        field("reason", "missingMapping"));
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
            ApplicationLog.write(logger.atWarn(), "dlrCorrelate", ApplicationLog.Status.ERROR,
                    field("provider", key.providerName()), field("providerMessageId", key.providerMessageId()),
                    field("reason", "mapError"), field("failureType", failure.getClass().getSimpleName()));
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
                ApplicationLog.write(logger.atWarn(), "dlrCorrelate", ApplicationLog.Status.ERROR,
                        field("sourceId", correlation.sourceId()), field("reason", "acceptedQueueRejected"));
            }
        } catch (RuntimeException failure) {
            failedHandoffs.increment();
            ApplicationLog.write(logger.atWarn(), "dlrCorrelate", ApplicationLog.Status.ERROR,
                    field("sourceId", correlation.sourceId()), field("reason", "acceptedQueueUnavailable"),
                    field("failureType", failure.getClass().getSimpleName()));
        }
    }
}
