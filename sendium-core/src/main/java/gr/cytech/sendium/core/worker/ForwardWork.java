package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.StandardMessage;

/** Work that can re-enter Accepted after a failed HTTP delivery. */
public abstract class ForwardWork extends StandardMessage {
    int forwardingAttempts;

    public int forwardingAttempts() {
        return forwardingAttempts;
    }

    public void restoreForwardingAttempts(int attempts) {
        if (attempts < 0) {
            throw new IllegalArgumentException("queuePayload|error|reason:negativeForwardingAttempts");
        }
        forwardingAttempts = attempts;
    }
}
