package gr.cytech.sendium.routing;

import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.external.filter.FilterException;
import gr.cytech.sendium.external.filter.FilterStatusCodes;
import gr.cytech.sendium.util.MessageTrace;
import io.micrometer.core.instrument.Counter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayDeque;

/** Dispatches Accepted work to its selected worker queue. */
public final class StandardOutboundDispatch {
    private static final Logger logger = LoggerFactory.getLogger(StandardOutboundDispatch.class);

    private StandardOutboundDispatch() {
    }

    /** Polls one accepted item. A routing miss is returned to Accepted; a worker rejection is terminal. */
    public static boolean dispatchAccepted(Queue<StandardMessage> accepted, StandardRoutingManager routing,
                                            Counter rejectedHandoffs) throws IOException {
        StandardMessage message = accepted.poll();
        return message != null && routeAccepted(message, accepted, routing, rejectedHandoffs);
    }

    /** Drains at most one batch; on an early stop, returns each untouched item to Accepted. */
    public static int dispatchAcceptedBatch(Queue<StandardMessage> accepted, StandardRoutingManager routing,
                                             Counter rejectedHandoffs, int max) throws IOException {
        if (max == 1) {
            return dispatchAccepted(accepted, routing, rejectedHandoffs) ? 1 : 0;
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

    private static boolean routeAccepted(StandardMessage message, Queue<StandardMessage> accepted,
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

    private static void returnToAccepted(Queue<StandardMessage> accepted, StandardMessage message) {
        try {
            if (!accepted.enqueue(message, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)) {
                logger.warn("outboundDispatch|error|sourceId:{}|reason:acceptedQueueRejected", MessageTrace.value(message.serial));
            }
        } catch (RuntimeException failure) {
            logger.warn("outboundDispatch|error|sourceId:{}|reason:acceptedQueueUnavailable|failureType:{}",
                    MessageTrace.value(message.serial), failure.getClass().getSimpleName());
        }
    }

    private static void recordRejectedHandoff(Counter counter, AbstractOutWorker<StandardMessage> worker,
                                              StandardMessage message, String reason) {
        counter.increment();
        logger.warn("outboundDispatch|error|sourceId:{}|worker:{}|reason:{}", MessageTrace.value(message.serial),
                MessageTrace.value(worker.getFullName()), MessageTrace.value(reason));
    }
}
