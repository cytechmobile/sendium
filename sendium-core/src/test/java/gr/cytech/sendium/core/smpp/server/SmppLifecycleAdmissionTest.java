package gr.cytech.sendium.core.smpp.server;

import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.pdu.Pdu;
import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.pdu.SubmitSmResp;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.storage.OutboundStage;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import gr.cytech.sendium.core.storage.PendingMessageStore;
import gr.cytech.sendium.core.storage.memory.MemoryPendingMessageStore;
import gr.cytech.sendium.core.storage.memory.MemoryRoutedWorkStore;
import gr.cytech.sendium.core.storage.memory.MemorySelectedRouterStore;
import gr.cytech.sendium.core.storage.pending.PendingMessageData;
import gr.cytech.sendium.core.worker.DisabledDlrProcessingTest;
import gr.cytech.sendium.core.worker.MemoryDlrReservations;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import utils.OutboundIngressFixture;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

@Timeout(10)
class SmppLifecycleAdmissionTest {
    @Test
    void rejectedAcceptedOfferDoesNotAcknowledgeSmppSubmission() {
        try (var worker = new TestWorker()) {
            var accepted = new Queue<>(new ArrayBlockingQueue<StandardMessage>(1));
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
            assertThat(worker.legacyQueue.isEmpty()).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"full", "recovery", "disabled"})
    void dlrPolicyRejectsBeforeSubmitSuccess(String scenario) throws Exception {
        var managed = DisabledDlrProcessingTest.selected(scenario.equals("disabled") ? "disabled" : "memory", 1);
        var policy = DisabledDlrProcessingTest.policy(managed);
        var pending = new MemoryPendingMessageStore<StandardMessage>(8, message -> PendingMessageData.capture(message).restore());
        try (var ignored = DisabledDlrProcessingTest.lifetime(managed);
             var coordinator = new DefaultOutboundCoordinator<>(pending, new MemorySelectedRouterStore<>(pending, 8),
                     new MemoryRoutedWorkStore<>(8, message -> PendingMessageData.capture(message).restore()), 8, policy);
             var worker = new TestWorker()) {
            coordinator.start();
            worker.setIngressCoordinator(coordinator);
            if (scenario.equals("full")) {
                worker.enqueueIn(submission("0500037F0201", "first", 1));
                assertThat(worker.responses.getLast().getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
            } else if (scenario.equals("recovery")) {
                ((MemoryDlrReservations) policy).beginRecovery(2);
            }
            worker.enqueueIn(submission(scenario.equals("full") ? "0500037F0202" : null, "rejected", 2));
            assertThat(worker.responses.getLast().getCommandStatus()).isEqualTo(scenario.equals("disabled") ?
                    SmppConstants.STATUS_SUBMITFAIL : SmppConstants.STATUS_THROTTLED);
            assertThat(worker.responses.getLast().getMessageId()).isNullOrEmpty();
            assertThat(pending.sourcesAfter(null, 8)).hasSize(scenario.equals("full") ? 1 : 0);
            var plain = submission(null, "eligible", 3);
            plain.pMsg.dlrReturnMetadata = null;
            plain.pMsg.acked = false;
            worker.enqueueIn(plain);
            assertThat(worker.responses.getLast().getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
            assertThat(worker.legacyQueue.isEmpty()).isTrue();
        }
    }

    @Test
    void successReferencesAcceptedHandle() throws Exception {
        try (var lifecycle = new OutboundIngressFixture(1); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            var event = submission(null, "hello", 42);
            worker.onResponse = response -> {
                var source = ArgumentCaptor.forClass(SourceId.class);
                verify(lifecycle.coordinator).accept(source.capture(), eq(event.pMsg));
                assertThat(source.getValue().value()).isEqualTo(UUID.fromString(response.getMessageId()));
                PendingMessageStore<StandardMessage> pending = lifecycle.pending;
                assertThat(pending.find(source.getValue()).orElseThrow().serial).isEqualTo(response.getMessageId());
            };
            worker.enqueueIn(event);
            assertThat(worker.responses).singleElement().satisfies(response -> {
                assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
                assertThat(response.getSequenceNumber()).isEqualTo(42);
                assertThat(response.getMessageId()).isEqualTo(event.pMsg.serial);
            });
            assertThat(event.waitingForResponse).isFalse();
            assertThat(worker.getInEventQueue()).isEmpty();
            assertThat(worker.legacyQueue.isEmpty()).isTrue();
            assertThat(lifecycle.coordinator.selectToRouter(1)).isEqualTo(1);
            var selected = lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            assertThat(selected.message().dlrReturnMetadata).isEqualTo(event.pMsg.dlrReturnMetadata);
            assertThat(selected.message().ctstamp).isEqualTo(event.localTimestamp.getTime());
            lifecycle.coordinator.discard(selected.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
        }
    }

    @Test
    void routesConcatenatedPartBeforeSiblingArrives() throws Exception {
        try (var lifecycle = new OutboundIngressFixture(2); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            worker.enqueueIn(submission("0500037F0201", "first", 1));

            assertThat(worker.responses).singleElement().satisfies(response ->
                    assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK));
            assertThat(lifecycle.coordinator.selectToRouter(2)).isEqualTo(1);
            var selected = lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            assertThat(selected.message().body).isEqualTo("first");
            assertThat(worker.getInEventQueue()).isEmpty();
        }
    }

    @Test
    void preservesSourceIdAndHeaderForIndependentPart() throws Exception {
        try (var lifecycle = new OutboundIngressFixture(2); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            var first = submission("0500037F0201", "first", 1);
            var second = submission("0500037F0202", "second", 2);
            worker.enqueueIn(first);
            worker.enqueueIn(second);

            assertThat(lifecycle.coordinator.selectToRouter(2)).isEqualTo(2);
            var routedFirst = lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            var routedSecond = lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            assertThat(first.pMsg.serial).isNotEqualTo(second.pMsg.serial);
            assertThat(routedFirst.sources()).containsExactly(new SourceId(UUID.fromString(worker.responses.getFirst().getMessageId())));
            assertThat(routedSecond.sources()).containsExactly(new SourceId(UUID.fromString(worker.responses.getLast().getMessageId())));
            assertThat(routedFirst.message().binheader).isEqualTo(first.pMsg.binheader);
            assertThat(routedSecond.message().binheader).isEqualTo(second.pMsg.binheader);
            assertThat(routedFirst.message().reassembledParts).isNullOrEmpty();
            assertThat(routedSecond.message().reassembledParts).isNullOrEmpty();
        }
    }

    static Stream<Arguments> admissionFailures() {
        return Stream.of(OutboundStorageException.Reason.values())
                .flatMap(reason -> Stream.of(Arguments.of(reason, false), Arguments.of(reason, true)));
    }

    @ParameterizedTest
    @MethodSource("admissionFailures")
    void rejectsPendingAdmissionFailures(OutboundStorageException.Reason reason, boolean hasHeader) {
        try (var lifecycle = new OutboundIngressFixture(1); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            var failure = new OutboundStorageException(OutboundStage.Role.PENDING, reason, "private backend details");
            doThrow(failure).when(lifecycle.pending).admit(any(), any());
            worker.enqueueIn(submission(hasHeader ? "0500037F0201" : null, "not accepted", 1));
            int expected = switch (reason) {
                case CAPACITY_EXCEEDED -> SmppConstants.STATUS_THROTTLED;
                case UNSUPPORTED -> SmppConstants.STATUS_SUBMITFAIL;
                default -> SmppConstants.STATUS_SYSERR;
            };
            assertThat(worker.responses).singleElement().satisfies(response -> {
                assertThat(response.getCommandStatus()).isEqualTo(expected);
                assertThat(response.getMessageId()).isNullOrEmpty();
            });
            assertThat(lifecycle.pending.sourcesAfter(null, 1)).isEmpty();
            assertThat(worker.getInEventQueue()).isEmpty();
            assertThat(worker.legacyQueue.isEmpty()).isTrue();
        }
    }

    @Test
    void unconfirmedPendingHandleIsNeverAcknowledged() {
        try (var lifecycle = new OutboundIngressFixture(1); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            doReturn(null).when(lifecycle.pending).admit(any(), any());
            worker.enqueueIn(submission(null, "not accepted", 1));
            assertThat(worker.responses).singleElement().satisfies(response ->
                    assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_SYSERR));
            assertThat(worker.legacyQueue.isEmpty()).isTrue();
        }
    }

    @Test
    void capacityAndShutdownStartRejectBeforeSuccessAndNeverFallBackToLegacyQueue() {
        try (var lifecycle = new OutboundIngressFixture(1); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            worker.enqueueIn(submission("0500037F0201", "accepted", 1));
            worker.enqueueIn(submission("0500037F0202", "full", 2));
            lifecycle.coordinator.beginShutdown();
            worker.enqueueIn(submission(null, "unavailable", 3));
            assertThat(worker.responses).extracting(SubmitSmResp::getCommandStatus)
                    .containsExactly(SmppConstants.STATUS_OK, SmppConstants.STATUS_THROTTLED, SmppConstants.STATUS_SYSERR);
            assertThat(worker.getInEventQueue()).isEmpty();
            assertThat(worker.legacyQueue.isEmpty()).isTrue();
        }
    }

    @Test
    void unsupportedHeaderIsRejectedUsingTheExistingReassemblyValidator() {
        try (var lifecycle = new OutboundIngressFixture(1); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            worker.enqueueIn(submission("not-a-supported-concatenation-header", "bad", 1));
            assertThat(worker.responses).singleElement().satisfies(response ->
                    assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_SUBMITFAIL));
            assertThat(worker.getInEventQueue()).isEmpty();
            assertThat(lifecycle.coordinator.selectToRouter(1)).isZero();
        }
    }

    @Test
    void ingressBindingCannotChangeAfterAdmission() {
        try (var lifecycle = new OutboundIngressFixture(1); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            worker.enqueueIn(submission(null, "one", 1));
            assertThatThrownBy(() -> worker.setIngressCoordinator(lifecycle.coordinator))
                    .isInstanceOf(IllegalStateException.class);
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
        private final Queue<StandardMessage> legacyQueue;
        private final List<SubmitSmResp> responses = new ArrayList<>();
        private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        private Consumer<SubmitSmResp> onResponse = ignored -> {};

        private TestWorker() {
            this(new Queue<>());
        }

        private TestWorker(Queue<StandardMessage> queue) {
            super(new SmppServerWorkerReassemblyTest.TestConfigurationProvider(), "ingress", queue);
            legacyQueue = queue;
            messagePartsHandler.stop();
            setMessagePartsHandler(new MessagePartsHandler<>(new CcatMessagePartsEventsListener(), 60_000, scheduler));
        }

        @Override
        public void enqueueOut(Pdu event) {
            var response = (SubmitSmResp) event;
            onResponse.accept(response);
            responses.add(response);
        }

        @Override
        public void close() {
            messagePartsHandler.stop();
            scheduler.shutdownNow();
        }
    }
}
