package gr.cytech.sendium.core.smpp.server;

import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.pdu.Pdu;
import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.pdu.SubmitSmResp;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import utils.ImmediateOfferQueue;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(10)
class SmppLifecycleAdmissionTest {
    @Test
    void rejectedAcceptedOfferDoesNotAcknowledgeSmppSubmission() {
        try (var worker = new TestWorker()) {
            var accepted = new ImmediateOfferQueue();
            worker.setAcceptedQueue(accepted);
            var first = submission("0500037F0201", "first", 1);
            var rejected = submission("0500037F0202", "rejected", 2);

            worker.enqueueIn(first);
            worker.enqueueIn(rejected);

            assertThat(worker.responses).extracting(SubmitSmResp::getCommandStatus)
                    .containsExactly(SmppConstants.STATUS_OK, SmppConstants.STATUS_THROTTLED);
            assertThat(worker.responses.getFirst().getMessageId()).isEqualTo(first.pMsg.serial);
            assertThat(worker.responses.getLast().getMessageId()).isNullOrEmpty();
            assertThat(accepted.poll()).isSameAs(first.pMsg);
            assertThat(accepted.poll()).isNull();
            assertThat(worker.getInEventQueue()).isEmpty();
        }
    }

    @Test
    void admissionExceptionBeforeInsertReturnsOneSystemError() {
        try (var worker = new TestWorker()) {
            var accepted = new Queue<StandardMessage>() {
                int attempts;

                @Override
                public boolean enqueue(StandardMessage message, long timeoutMillis) {
                    attempts++;
                    throw new IllegalStateException("admission unavailable");
                }
            };
            worker.setAcceptedQueue(accepted);

            worker.enqueueIn(submission("0500037F0201", "first", 1));

            assertThat(accepted.attempts).isOne();
            assertThat(worker.responses).extracting(SubmitSmResp::getCommandStatus)
                    .containsExactly(SmppConstants.STATUS_SYSERR);
            assertThat(worker.responses.getFirst().getMessageId()).isNullOrEmpty();
            assertThat(accepted.isEmpty()).isTrue();
            assertThat(worker.getInEventQueue()).isEmpty();
        }
    }

    @Test
    void acceptedQueueRoutesEachPartWithoutWaitingForSiblings() {
        try (var worker = new TestWorker()) {
            var accepted = new Queue<StandardMessage>();
            worker.setAcceptedQueue(accepted);
            var first = submission("0500037F0201", "first", 1);
            var second = submission("0500037F0202", "second", 2);

            worker.enqueueIn(first);
            assertThat(accepted.poll()).isSameAs(first.pMsg);
            worker.enqueueIn(second);
            assertThat(accepted.poll()).isSameAs(second.pMsg);

            assertThat(worker.responses).extracting(SubmitSmResp::getMessageId)
                    .containsExactly(first.pMsg.serial, second.pMsg.serial).doesNotHaveDuplicates();
            assertThat(first.pMsg.binheader).isEqualTo("0500037F0201");
            assertThat(second.pMsg.binheader).isEqualTo("0500037F0202");
            assertThat(worker.getInEventQueue()).isEmpty();
        }
    }

    @Test
    void unsupportedHeaderIsRejectedBeforeAdmission() {
        try (var worker = new TestWorker()) {
            var accepted = new Queue<StandardMessage>();
            worker.setAcceptedQueue(accepted);
            worker.enqueueIn(submission("0100", "unsupported", 1));

            assertThat(worker.responses).extracting(SubmitSmResp::getCommandStatus)
                    .containsExactly(SmppConstants.STATUS_SUBMITFAIL);
            assertThat(accepted.isEmpty()).isTrue();
            assertThat(worker.getInEventQueue()).isEmpty();
        }
    }

    private static InEvent<StandardMessage> submission(String udh, String body, int sequence) {
        var message = new StandardMessage();
        message.from = "sender";
        message.to = "306900000001";
        message.owner_id = "account-a";
        message.systemId = "system-a";
        message.body = body;
        message.binheader = udh;
        message.acked = true;
        message.dlrReturnMetadata = DlrReturnMetadata.smpp("account-a", "system-a", message.from, message.to);
        var request = new SubmitSm();
        request.setSequenceNumber(sequence);
        return new InEvent<>(message, request, 1, new Timestamp(1_000));
    }

    private static final class TestWorker extends SmppServerWorker<StandardMessage> implements AutoCloseable {
        private final List<SubmitSmResp> responses = new ArrayList<>();

        private TestWorker() {
            super(new SmppServerWorkerReassemblyTest.TestConfigurationProvider(), "ingress", new Queue<>());
        }

        @Override
        public void enqueueOut(Pdu event) {
            responses.add((SubmitSmResp) event);
        }

        @Override
        public void close() {
            messagePartsHandler.stop();
        }
    }
}
