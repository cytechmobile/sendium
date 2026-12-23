package gr.cytech.sendium.core.smpp.server;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.MessageUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static gr.cytech.sendium.util.ApplicationLog.field;

/**
 * This class implements a handler that collects message parts for various concatenated
 * messages and notifies the registered listener when either all the parts of a message have been
 * received or when the configured {@link MessagePartsHandler#timeoutInMilliseconds} has passed.
 * The message parts must have a valid UDH information in the {@link StandardMessage#binheader} based on the
 * {@link MessagePartsHandler#isSupportedMessagePart(StandardMessage)}.
 */
public class MessagePartsHandler<M extends StandardMessage> {
    private static final Logger logger = LoggerFactory.getLogger(MessagePartsHandler.class);

    private final Map<String, SortedSet<M>> pendingMessageParts;
    private final Map<String, Future<Boolean>> scheduledTasks;
    private final MessagePartsEventsListener<M> listener;

    private volatile long timeoutInMilliseconds;
    private ScheduledThreadPoolExecutor executor;

    public MessagePartsHandler(MessagePartsEventsListener<M> listener, long timeoutInMilliseconds, ScheduledThreadPoolExecutor executor) {
        this.timeoutInMilliseconds = timeoutInMilliseconds;
        this.pendingMessageParts = new ConcurrentHashMap<>();
        this.scheduledTasks = new ConcurrentHashMap<>();
        this.listener = listener;
        this.executor = executor;
    }

    public MessagePartsHandler(MessagePartsEventsListener<M> listener, long timeoutInMilliseconds) {
        this(listener, timeoutInMilliseconds, new ScheduledThreadPoolExecutor(
                1,
                Thread.ofVirtual()
                        .name(listener.getName() + "-MessagePartsHandler-Executor-", 1)
                        .uncaughtExceptionHandler((thread, throwable) ->
                                ApplicationLog.write(logger.atWarn().setCause(throwable), "MessagePartsHandlerExecutor",
                                        ApplicationLog.Status.ERROR, field("listener", listener.getName()),
                                        field("reason", "uncaught-exception")))
                        .factory()));
    }

    public synchronized boolean stop() {
        ApplicationLog.write(logger.atInfo(), "stoppingMessagePartsHandler", ApplicationLog.Status.SUCCESS,
                field("listener", listener.getName()));

        executor.shutdown();

        for (Map.Entry<String, SortedSet<M>> entry : pendingMessageParts.entrySet()) {
            DelayedMessagePartsTask task = new DelayedMessagePartsTask(entry.getKey());
            task.call();
        }

        ApplicationLog.write(logger.atInfo(), "stoppedMessagePartsHandler", ApplicationLog.Status.SUCCESS,
                field("listener", listener.getName()));
        return true;
    }

    public void setTimeoutInMilliseconds(long timeoutInMilliseconds) {
        this.timeoutInMilliseconds = timeoutInMilliseconds;
    }

    public long getTimeoutInMilliseconds() {
        return timeoutInMilliseconds;
    }

    /**
     * Adds the part in the list of the received parts of the provided message. The message reference
     * is extracted based on the UDH information in the binheader field. In case the current part
     * is the last pending of the specific message the {@link MessagePartsEventsListener#onMessagePartsHandlingEvent}
     * is called. This method is thread safe, so that if many threads are adding parts for the same message the listener
     * will get notified only once with the sorted list of all the received parts.
     *
     * @param part The part to be added. It must be a valid part based on the {@link MessagePartsHandler#isSupportedMessagePart}
     * @throws IllegalArgumentException If the {@link MessagePartsHandler#isSupportedMessagePart} return false
     */
    public synchronized void addMessagePart(M part) throws IllegalArgumentException {
        if (!isSupportedMessagePart(part)) {
            throw new IllegalArgumentException("The provided message part does not contain a supported UDH");
        }
        String msgRefNum = MessageUtil.getMessageReference(part);
        SortedSet<M> receivedParts = pendingMessageParts.computeIfAbsent(msgRefNum,
                k -> new ConcurrentSkipListSet<>(new MessagePartsComparator()));

        ApplicationLog.write(logger.atDebug(), "addMessagePart", ApplicationLog.Status.SUCCESS,
                field("msgRefNum", msgRefNum), field("udh", part.binheader));
        if (!receivedParts.add(part)) {
            listener.onDuplicateMessagePart(receivedParts.tailSet(part).first(), part);
        }

        scheduledTasks.computeIfAbsent(msgRefNum, this::scheduleDelayedMessagePartsTask);

        if (receivedParts.size() == MessageUtil.getNumberOfTotalParts(part)) {
            List<M> messageParts = cancelScheduledDelayedMessagePartsTask(msgRefNum);
            if (messageParts != null && !messageParts.isEmpty()) {
                listener.onMessagePartsHandlingEvent(MessagePartsEventType.COMPLETE, messageParts);
            }
        }
    }

    private Future<Boolean> scheduleDelayedMessagePartsTask(String msgRefNum) {
        Callable<Boolean> delayedCall = new DelayedMessagePartsTask(msgRefNum);
        Future<Boolean> futureCall = executor.schedule(delayedCall, timeoutInMilliseconds, TimeUnit.MILLISECONDS);
        return futureCall;
    }

    /**
     * Cancels the scheduled delayed task for the given msgRefNum
     *
     * @param msgRefNum The reference number, common among all parts of the message
     * @return A list of the received parts
     */
    private List<M> cancelScheduledDelayedMessagePartsTask(String msgRefNum) {
        Future<Boolean> futureCall = scheduledTasks.remove(msgRefNum);
        if (futureCall != null) {
            futureCall.cancel(false);
        }
        Set<M> parts = pendingMessageParts.remove(msgRefNum);
        return parts == null ? null : new ArrayList<>(parts);
    }

    /**
     * Checks if the provided message contains a valid UDH that represents a part of either
     * an 8-bit or a 16-bit concatenated message. For more information check the
     * {@link MessageUtil#is8BitMessagePart} and {@link MessageUtil#is16BitMessagePart}
     *
     * @param message The message to be checked
     * @return True if the provided message has a supported UDH format
     */
    public boolean isSupportedMessagePart(M message) {
        return MessageUtil.is8BitMessagePart(message) || MessageUtil.is16BitMessagePart(message);
    }

    public enum MessagePartsEventType { COMPLETE, DELAYED }

    /**
     * This class implements a Comparator that checks the order of the received
     * parts of a {@link StandardMessage} based on the reference information encapsulated
     * in the {@link StandardMessage#binheader}. The part must be a valid based on the
     * {@link MessagePartsHandler#isSupportedMessagePart}
     */
    private class MessagePartsComparator implements Comparator<M> {
        public int compare(M part1, M part2) {
            int numOfPart1 = MessageUtil.getNumberOfCurrentPart(part1);
            int numOfPart2 = MessageUtil.getNumberOfCurrentPart(part2);

            return Integer.compare(numOfPart1, numOfPart2);
        }
    }

    /**
     * This runnable is executed when the configured {@link MessagePartsHandler#timeoutInMilliseconds}
     * expires without having received all the parts of a message. All receive parts
     */
    public class DelayedMessagePartsTask implements Runnable, Callable<Boolean> {
        private final String msgRefNum;
        private final SortedSet<M> expectedParts;

        public DelayedMessagePartsTask(String msgRefNum) {
            this.msgRefNum = msgRefNum;
            this.expectedParts = pendingMessageParts.get(msgRefNum);
        }

        public void run() {
            handleReceivedParts();
        }

        public Boolean call() {
            return handleReceivedParts();
        }

        private boolean handleReceivedParts() {
            synchronized (MessagePartsHandler.this) {
                return handleCurrentGroup();
            }
        }

        private boolean handleCurrentGroup() {
            try {
                // WHY: A cancelled timer may still run after the reference has been reused for a new group.
                if (expectedParts != null && pendingMessageParts.get(msgRefNum) == expectedParts) {
                    pendingMessageParts.remove(msgRefNum);
                    Future<Boolean> task = scheduledTasks.remove(msgRefNum);
                    if (task != null) {
                        task.cancel(false);
                    }
                    listener.onMessagePartsHandlingEvent(MessagePartsEventType.DELAYED, new ArrayList<>(expectedParts));
                }
            } catch (Exception ex) {
                ApplicationLog.write(logger.atError(), "handleDelayedMessageParts", ApplicationLog.Status.ERROR,
                        field("msgRefNum", msgRefNum));
                return false;
            }
            return true;
        }
    }
}
