package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.StandardMessage;

import java.util.Collection;

public interface OutboundQueue<T extends StandardMessage> {
    boolean enqueue(T message, long timeoutMillis);

    T poll();

    T dequeue(long timeoutMillis) throws InterruptedException;

    int drainTo(Collection<T> destination, int max);

    int size();
}
