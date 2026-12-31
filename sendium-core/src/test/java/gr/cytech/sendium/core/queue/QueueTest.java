package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.StandardMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class QueueTest {

    @Test
    void timedEnqueueReturnsFalseForAFullQueue() {
        var queue = new Queue<>(new ArrayBlockingQueue<StandardMessage>(1));
        var first = message("first", 1);
        assertThat(queue.enqueue(first, 20)).isTrue();
        assertThat(queue.enqueue(message("blocked", 1), 20)).isFalse();
        assertThat(queue.poll()).isSameAs(first);
        assertThat(queue.poll()).isNull();
    }

    @Test
    void defaultQueueDequeuesInFifoOrder() throws Exception {
        Queue<StandardMessage> queue = new Queue<>();
        StandardMessage first = message("first", 1);
        StandardMessage second = message("second", 3);

        queue.enqueue(first);
        queue.enqueue(second);

        assertThat(queue.dequeue(100)).isSameAs(first);
        assertThat(queue.dequeue(100)).isSameAs(second);
        assertThat(queue.isEmpty()).isTrue();
    }

    @Test
    void priorityQueueDequeuesHighestPriorityFirst() throws Exception {
        Queue<StandardMessage> queue = new Queue<>(true);
        StandardMessage low = message("low", StandardMessage.LOW_PRIORITY);
        StandardMessage high = message("high", StandardMessage.HIGH_PRIORITY);
        StandardMessage normal = message("normal", StandardMessage.NORMAL_PRIORITY);

        queue.enqueue(low);
        queue.enqueue(high);
        queue.enqueue(normal);

        assertThat(queue.dequeue(100)).isSameAs(high);
        assertThat(queue.dequeue(100)).isSameAs(normal);
        assertThat(queue.dequeue(100)).isSameAs(low);
    }

    @Test
    void setHonourPrioritiesSwitchesImplementationAndPreservesMessages() throws Exception {
        Queue<StandardMessage> queue = new Queue<>();
        StandardMessage low = message("low", StandardMessage.LOW_PRIORITY);
        StandardMessage high = message("high", StandardMessage.HIGH_PRIORITY);
        queue.enqueue(low);
        queue.enqueue(high);

        boolean changed = queue.setHonourPriorities(true);

        assertThat(changed).isTrue();
        assertThat(queue.dequeue(100)).isSameAs(high);
        assertThat(queue.dequeue(100)).isSameAs(low);
        assertThat(queue.setHonourPriorities(true)).isFalse();
    }

    @Test
    void enqueueNullDoesNotChangeQueue() throws Exception {
        Queue<StandardMessage> queue = new Queue<>();

        queue.enqueue(null);

        assertThat(queue.size()).isZero();
        assertThat(queue.dequeue(10)).isNull();
    }

    @Test
    void enqueueTraceContainsIdentifiersButNotThePayload() throws InterruptedException {
        var queue = new Queue<StandardMessage>();
        var message = message("gateway-id", 1);
        message.from = "private-sender";
        message.to = "private-recipient";
        message.body = "private-body";

        var logger = Logger.getLogger(Queue.class.getName());
        var previousLevel = logger.getLevel();
        var handler = mock(Handler.class);
        logger.setLevel(org.jboss.logmanager.Level.TRACE);
        logger.addHandler(handler);
        try {
            queue.enqueue(message);
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
        }

        var record = ArgumentCaptor.forClass(LogRecord.class);
        verify(handler).publish(record.capture());
        assertThat(record.getValue().getMessage()).startsWith("beginQueueEnqueue|success|serial:gateway-id|")
                .doesNotContain("private-sender", "private-recipient", "private-body");
        assertThat(queue.poll()).isSameAs(message);
    }

    @Test
    void drainToQueueWithMaxMovesOnlyRequestedMessages() throws Exception {
        Queue<StandardMessage> source = new Queue<>();
        Queue<StandardMessage> target = new Queue<>();
        StandardMessage first = message("first", 1);
        StandardMessage second = message("second", 1);
        StandardMessage third = message("third", 1);
        source.enqueue(first);
        source.enqueue(second);
        source.enqueue(third);

        int drained = source.drainTo(target, 2);

        assertThat(drained).isEqualTo(2);
        assertThat(source.size()).isEqualTo(1);
        assertThat(target.size()).isEqualTo(2);
        assertThat(target.dequeue(100)).isSameAs(first);
        assertThat(target.dequeue(100)).isSameAs(second);
        assertThat(source.poll()).isSameAs(third);
        assertThat(source.poll()).isNull();
    }

    @Test
    void drainToCollectionReturnsTransferredCount() throws Exception {
        Queue<StandardMessage> queue = new Queue<>();
        var first = message("first", 1);
        var second = message("second", 1);
        queue.enqueue(first);
        queue.enqueue(second);
        ArrayList<StandardMessage> messages = new ArrayList<>();

        int drained = queue.drainTo(messages);

        assertThat(drained).isEqualTo(2);
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).isSameAs(first);
        assertThat(messages.get(1)).isSameAs(second);
        assertThat(queue.isEmpty()).isTrue();
    }

    @Test
    void limitedDrainAppendsInOrderAndCountsOnlyTransferredMessages() throws Exception {
        Queue<StandardMessage> queue = new Queue<>();
        var first = message("first", 1);
        var second = message("second", 1);
        var third = message("third", 1);
        queue.enqueue(first);
        queue.enqueue(second);
        queue.enqueue(third);
        var existing = message("existing", 1);
        var messages = new ArrayList<StandardMessage>();
        messages.add(existing);

        int drained = queue.drainTo(messages, 2);

        assertThat(drained).isEqualTo(2);
        assertThat(messages).hasSize(3);
        assertThat(messages.get(0)).isSameAs(existing);
        assertThat(messages.get(1)).isSameAs(first);
        assertThat(messages.get(2)).isSameAs(second);
        assertThat(queue.poll()).isSameAs(third);
        assertThat(queue.poll()).isNull();
    }

    @Test
    void setHonourPrioritiesPreservesTheCustomBackingQueue() {
        var backing = new SynchronousQueue<StandardMessage>();
        Queue<StandardMessage> queue = new Queue<>(backing);

        boolean changed = queue.setHonourPriorities(true);

        assertThat(changed).isFalse();
        assertThat(queue.getInternalQueue()).isSameAs(backing);
    }

    private StandardMessage message(String serial, int priority) {
        StandardMessage message = new StandardMessage();
        message.serial = serial;
        message.priority = priority;
        return message;
    }
}
