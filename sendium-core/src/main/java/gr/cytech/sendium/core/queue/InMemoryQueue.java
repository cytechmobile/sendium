package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.StandardMessage;

import java.util.Collection;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

final class InMemoryQueue<T extends StandardMessage> implements OutboundQueue<T> {
    private final BlockingQueue<T> backing;

    InMemoryQueue(BlockingQueue<T> backing) {
        this.backing = backing;
    }

    BlockingQueue<T> backing() {
        return backing;
    }

    @Override
    public boolean enqueue(T message, long timeoutMillis) {
        try {
            return backing.offer(message, timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public T poll() {
        return backing.poll();
    }

    @Override
    public T dequeue(long timeoutMillis) throws InterruptedException {
        return backing.poll(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public int drainTo(Collection<T> destination, int max) {
        return backing.drainTo(destination, max);
    }

    @Override
    public int size() {
        return backing.size();
    }
}
