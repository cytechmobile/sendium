package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.StandardMessage;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Objects;

abstract class PersistentQueue extends Queue<StandardMessage> {
    final JdbcQueue storage;

    PersistentQueue(JdbcQueue storage) {
        super(storage);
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
    public StandardMessage dequeue() throws InterruptedException {
        return storage.dequeue();
    }

    @Override
    public boolean isEmpty() {
        return storage.isEmpty();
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
    public int drainTo(Collection<StandardMessage> destination) {
        Objects.requireNonNull(destination);
        // WHY: The legacy unbounded overload has never removed persistent items.
        return 0;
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
    public String toString() {
        return storage.toString();
    }
}
