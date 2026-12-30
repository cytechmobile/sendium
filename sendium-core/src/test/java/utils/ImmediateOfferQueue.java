package utils;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;

import java.util.concurrent.ArrayBlockingQueue;

public class ImmediateOfferQueue extends Queue<StandardMessage> {
    public ImmediateOfferQueue() {
        super(new ArrayBlockingQueue<>(1));
    }

    @Override
    public boolean enqueue(StandardMessage message, long timeoutMillis) {
        return offer(message);
    }
}
