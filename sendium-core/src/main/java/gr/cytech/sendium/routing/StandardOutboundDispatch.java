package gr.cytech.sendium.routing;

import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.OutboundQueue;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.external.filter.FilterException;
import gr.cytech.sendium.external.filter.FilterStatusCodes;
import gr.cytech.sendium.util.ApplicationLog;
import io.micrometer.core.instrument.Counter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayDeque;

import static gr.cytech.sendium.util.ApplicationLog.field;

public final class StandardOutboundDispatch {
    private static final Logger logger = LoggerFactory.getLogger(StandardOutboundDispatch.class);

    private StandardOutboundDispatch() {
    }

    public static boolean dispatchAccepted(Queue<StandardMessage> accepted, StandardRoutingManager routing,
                                            Counter rejectedHandoffs) throws IOException {
        return dispatchAcceptedBatch(accepted, routing, rejectedHandoffs, 1) != 0;
    }

    public static int dispatchAcceptedBatch(Queue<StandardMessage> accepted, StandardRoutingManager routing,
                                              Counter rejectedHandoffs, int max) throws IOException {
        return dispatchAcceptedBatch((OutboundQueue<StandardMessage>) accepted, routing, rejectedHandoffs, max);
    }

    public static int dispatchAcceptedBatch(OutboundQueue<StandardMessage> accepted, StandardRoutingManager routing,
                                             Counter rejectedHandoffs, int max) throws IOException {
        if (max == 1) {
            StandardMessage message = accepted.poll();
            return message != null && routeAccepted(message, accepted, routing, rejectedHandoffs) ? 1 : 0;
        }
        var batch = new ArrayDeque<StandardMessage>();
        int routed = 0;
        try {
            accepted.drainTo(batch, max);
            while (!batch.isEmpty() && routeAccepted(batch.removeFirst(), accepted, routing, rejectedHandoffs)) {
                routed++;
            }
        } finally {
            batch.forEach(message -> returnToAccepted(accepted, message));
        }
        return routed;
    }

    private static boolean routeAccepted(StandardMessage message, OutboundQueue<StandardMessage> accepted,
                                          StandardRoutingManager routing, Counter rejectedHandoffs) throws IOException {
        RoutingLookupResult result;
        try {
            result = routing.lookupForLifecycle(message);
        } catch (FilterException failure) {
            if (failure.getStatusCode() == FilterStatusCodes.DROP) {
                return true;
            }
            if (failure.getStatusCode() == FilterStatusCodes.RETRY) {
                message.rtxCnt++;
            }
            returnToAccepted(accepted, message);
            throw failure;
        } catch (IOException | RuntimeException failure) {
            returnToAccepted(accepted, message);
            throw failure;
        }

        if (result.getDestinations().size() != 1) {
            returnToAccepted(accepted, message);
            return false;
        }

        @SuppressWarnings("unchecked")
        var worker = (AbstractOutWorker<StandardMessage>) result.getDestinations().getFirst();
        try {
            if (worker.enqueue(message, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)) {
                return true;
            }
            recordRejectedHandoff(rejectedHandoffs, worker, message, "workerQueueRejected");
        } catch (RuntimeException failure) {
            recordRejectedHandoff(rejectedHandoffs, worker, message, failure.getClass().getSimpleName());
        }
        return true;
    }

    private static void returnToAccepted(OutboundQueue<StandardMessage> accepted, StandardMessage message) {
        try {
            if (!accepted.enqueue(message, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)) {
                ApplicationLog.write(logger.atWarn(), "outboundDispatch", ApplicationLog.Status.ERROR,
                        field("sourceId", message.serial), field("reason", "acceptedQueueRejected"));
            }
        } catch (RuntimeException failure) {
            ApplicationLog.write(logger.atWarn(), "outboundDispatch", ApplicationLog.Status.ERROR,
                    field("sourceId", message.serial), field("reason", "acceptedQueueUnavailable"),
                    field("failureType", failure.getClass().getSimpleName()));
        }
    }

    private static void recordRejectedHandoff(Counter counter, AbstractOutWorker<StandardMessage> worker,
                                              StandardMessage message, String reason) {
        counter.increment();
        ApplicationLog.write(logger.atWarn(), "outboundDispatch", ApplicationLog.Status.ERROR,
                field("sourceId", message.serial), field("worker", worker.getFullName()), field("reason", reason));
    }
}
