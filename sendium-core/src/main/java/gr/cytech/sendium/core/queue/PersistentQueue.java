package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.util.ApplicationLog;

import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.BlockingQueue;

abstract class PersistentQueue extends Queue<StandardMessage> {
    final JdbcQueue storage;

    PersistentQueue(JdbcQueue storage) {
        this.storage = storage;
    }

    @Override
    public boolean offer(StandardMessage message) {
        return storage.offer(message);
    }

    @Override
    public void enqueue(StandardMessage message) {
        storage.enqueue(message);
    }

    @Override
    public boolean enqueue(StandardMessage message, long timeoutMillis) {
        return storage.enqueue(message, timeoutMillis);
    }

    @Override
    public StandardMessage poll() {
        return storage.poll();
    }

    @Override
    public StandardMessage dequeue() throws InterruptedException {
        return storage.dequeue();
    }

    @Override
    public StandardMessage dequeue(long timeoutMillis) throws InterruptedException {
        return storage.dequeue(timeoutMillis);
    }

    @Override
    public boolean isEmpty() {
        return storage.isEmpty();
    }

    @Override
    public int size() {
        return storage.size();
    }

    @Override
    public boolean setHonourPriorities(boolean priorities) {
        return storage.setHonourPriorities(priorities);
    }

    @Override
    public boolean addAll(Collection<StandardMessage> messages) {
        return storage.addAll(messages);
    }

    @Override
    public int drainTo(Collection<StandardMessage> destination, int max) {
        return storage.drainTo(destination, max);
    }

    @Override
    public int drainTo(Queue<StandardMessage> destination, int max) {
        if (destination instanceof PersistentQueue queue && storage.sharesStorageWith(queue.storage)) {
            return 0;
        }
        var messages = new ArrayList<StandardMessage>();
        storage.drainTo(messages, max);
        destination.addAll(messages);
        return messages.size();
    }

    @Override
    public BlockingQueue<StandardMessage> getInternalQueue() {
        throw new UnsupportedOperationException(ApplicationLog.format("inspectQueue", ApplicationLog.Status.ERROR,
                ApplicationLog.field("reason", "noInMemoryBacking")));
    }

    @Override
    public String toString() {
        return storage.toString();
    }
}
