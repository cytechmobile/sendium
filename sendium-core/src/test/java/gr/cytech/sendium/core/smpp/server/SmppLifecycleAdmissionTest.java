package gr.cytech.sendium.core.smpp.server;

import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.pdu.Pdu;
import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.pdu.SubmitSmResp;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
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

    static Stream<Arguments> admissionFailures() {
        return Stream.of(OutboundStorageException.Reason.values())
                .flatMap(reason -> Stream.of(Arguments.of(reason, false), Arguments.of(reason, true)));
    }

    @ParameterizedTest
    @MethodSource("admissionFailures")
    void rejectsPendingAdmissionFailures(OutboundStorageException.Reason reason, boolean held) {
        try (var lifecycle = new OutboundIngressFixture(1); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            var failure = new OutboundStorageException(OutboundStage.Role.PENDING, reason, "private backend details");
            if (held) {
                doThrow(failure).when(lifecycle.pending).admitPart(any(), any(), any());
            } else {
                doThrow(failure).when(lifecycle.pending).admit(any(), any());
            }
            worker.enqueueIn(submission(held ? "0500037F0201" : null, "not accepted", 1));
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
    void multipartSuccessFollowsMembershipAdmission() throws Exception {
        try (var lifecycle = new OutboundIngressFixture(2); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            worker.onResponse = response -> {
                var accepted = worker.getInEventQueue().peek();
                assertThat(accepted.sourceIds).hasSize(1);
                assertThat(accepted.sourceIds.iterator().next().value()).isEqualTo(
                        UUID.fromString(response.getMessageId()));
                accepted.sourceIds.forEach(source -> assertThat(lifecycle.pending.find(source)).isPresent());
                accepted.sourceIds.forEach(source -> assertThat(lifecycle.pending.findMultipart(source)).hasValueSatisfying(membership -> {
                    assertThat(membership.source()).isEqualTo(source);
                    assertThat(membership.key().total()).isEqualTo(2);
                    assertThat(membership.deadline()).isNotNull();
                }));
                assertThat(lifecycle.coordinator.selectToRouter(2)).isZero();
            };
            var first = submission("0500037F0201", "Hello ", 1);
            worker.enqueueIn(first);
            var firstAccepted = worker.getInEventQueue().remove();
            worker.handleIngressMessages(List.of(firstAccepted));
            assertThat(worker.responses).hasSize(1);
            assertThat(lifecycle.coordinator.selectToRouter(2)).isZero();
            var second = submission("0500037F0202", "world", 2);
            worker.enqueueIn(second);
            var secondAccepted = worker.getInEventQueue().remove();
            worker.handleIngressMessages(List.of(secondAccepted));
            var ready = worker.getInEventQueue().remove();
            Set<SourceId> sources = new HashSet<>(firstAccepted.sourceIds);
            sources.addAll(secondAccepted.sourceIds);
            assertThat(ready.sourceIds).isEqualTo(sources);
            assertThat(sources).extracting(SourceId::value).containsExactlyInAnyOrder(
                    UUID.fromString(first.pMsg.serial), UUID.fromString(second.pMsg.serial));
            assertThat(ready.submitSm).isNull();
            assertThat(ready.waitingForResponse).isFalse();
            assertThat(ready.pMsg.body).isEqualTo("Hello world");
            assertThat(ready.pMsg.reassembledParts).containsExactly(first.pMsg.serial, second.pMsg.serial);
            assertThat(lifecycle.pending.find(firstAccepted.sourceIds.iterator().next()).orElseThrow().body).isEqualTo("Hello ");
            worker.handleIngressMessages(List.of(ready));
            assertThat(lifecycle.coordinator.selectToRouter(2)).isEqualTo(1);
            var selected = lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            assertThat(selected.sources()).isEqualTo(sources);
            assertThat(selected.message().body).isEqualTo("Hello world");
            lifecycle.coordinator.recordToRouted(selected, new Destination<>("provider", selected.message()));
            var work = lifecycle.coordinator.takeFromRouted("provider", Duration.ZERO).orElseThrow();
            lifecycle.coordinator.complete(work.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
            sources.forEach(source -> assertThat(lifecycle.pending.find(source)).isEmpty());
            assertThat(worker.responses).hasSize(2).allSatisfy(response ->
                    assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK));
            assertThat(worker.legacyQueue.isEmpty()).isTrue();
        }
    }

    @Test
    void publicationFailureRetriesPreparedWorkWithoutAnotherAcknowledgementOrReassembly() throws Exception {
        try (var lifecycle = new OutboundIngressFixture(2); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            worker.enqueueIn(submission("0500037F0201", "one", 1));
            worker.enqueueIn(submission("0500037F0202", "two", 2));
            worker.processQueued();
            var ready = worker.getInEventQueue().remove();
            doThrow(new OutboundStorageException(OutboundStage.Role.PENDING,
                    OutboundStorageException.Reason.UNAVAILABLE, "publication unavailable"))
                    .when(lifecycle.coordinator).makeHeldReady(any(), any());
            worker.handleIngressMessages(List.of(ready));
            assertThat(worker.getInEventQueue()).containsExactly(ready);
            assertThat(lifecycle.coordinator.selectToRouter(2)).isZero();
            ready.sourceIds.forEach(source -> assertThat(lifecycle.pending.find(source)).isPresent());
            doCallRealMethod().when(lifecycle.coordinator).makeHeldReady(any(), any());
            worker.processQueued();
            assertThat(lifecycle.coordinator.selectToRouter(2)).isEqualTo(1);
            assertThat(lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow().message().body).isEqualTo("onetwo");
            assertThat(worker.responses).hasSize(2);
        }
    }

    @Test
    void expiryPublishesEachAcceptedPartIndependently() throws Exception {
        try (var lifecycle = new OutboundIngressFixture(2); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            var first = submission("0500037F0301", "one", 1);
            var third = submission("0500037F0303", "three", 3);
            worker.enqueueIn(first);
            worker.enqueueIn(third);
            worker.processQueued();
            worker.expire(first.pMsg, lifecycle.pending);
            var events = worker.queued();
            assertThat(events).hasSize(2).allSatisfy(event -> {
                assertThat(event.sourceIds).hasSize(1);
                assertThat(event.submitSm).isNull();
            });
            worker.handleIngressMessages(events);
            assertThat(lifecycle.coordinator.selectToRouter(2)).isEqualTo(2);
            var one = lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            var three = lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            assertThat(one.message().body).isEqualTo("one");
            assertThat(three.message().body).isEqualTo("three");
            assertThat(one.sources()).doesNotContainAnyElementsOf(three.sources());
            assertThat(worker.responses).hasSize(2);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void repeatedOrdinalKeepsFirstPayloadAndCompletesAllAcceptedSources(boolean delayDuplicateNotification) throws Exception {
        try (var lifecycle = new OutboundIngressFixture(4); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            worker.enqueueIn(submission("0500037F0301", "first-", 1));
            var repeated = submission("0500037F0301", "repeated", 2);
            worker.enqueueIn(repeated);
            SourceId repeatedSource = new SourceId(UUID.fromString(repeated.pMsg.serial));
            worker.enqueueIn(submission("0500037F0302", "second-", 3));
            worker.enqueueIn(submission("0500037F0303", "third", 4));
            var raw = worker.queued();
            var duplicateEvents = raw.stream().filter(event -> event.pMsg == repeated.pMsg).toList();
            worker.handleIngressMessages(delayDuplicateNotification
                    ? raw.stream().filter(event -> event.pMsg != repeated.pMsg).toList() : raw);
            var ready = worker.getInEventQueue().remove();
            assertThat(ready.sourceIds).hasSize(3);
            assertThat(ready.sourceIds).doesNotContain(repeatedSource);
            assertThat(ready.pMsg.body).isEqualTo("first-second-third");
            assertThat(ready.pMsg.reassembledParts).hasSize(3);
            worker.handleIngressMessages(List.of(ready));
            lifecycle.coordinator.selectToRouter(1);
            var selected = lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            assertThat(selected.sources()).hasSize(4).contains(repeatedSource);
            var handoff = new CompletableFuture<Void>();
            var completion = lifecycle.coordinator.discard(selected.id(), handoff).toCompletableFuture();
            assertThat(completion).isNotDone();
            selected.sources().forEach(source -> assertThat(lifecycle.pending.find(source)).isPresent());
            handoff.complete(null);
            completion.join();
            ready.sourceIds.forEach(source -> assertThat(lifecycle.pending.find(source)).isEmpty());
            assertThat(lifecycle.pending.find(repeatedSource)).isEmpty();
            if (delayDuplicateNotification) {
                worker.handleIngressMessages(duplicateEvents);
            }
            assertThat(worker.getInEventQueue()).isEmpty();
            assertThat(lifecycle.coordinator.selectToRouter(1)).isZero();
            assertThat(worker.responses).hasSize(4).allSatisfy(response ->
                    assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK));
        }
    }

    @Test
    void expiredOriginalOwnsDuplicateWithoutRoutingItsPayload() throws Exception {
        try (var lifecycle = new OutboundIngressFixture(2); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            var original = submission("0500037F0301", "first", 1);
            var duplicate = submission("0500037F0301", "ignored", 2);
            worker.enqueueIn(original);
            worker.enqueueIn(duplicate);
            var duplicateSource = new SourceId(UUID.fromString(duplicate.pMsg.serial));
            var raw = worker.queued();
            worker.handleIngressMessages(raw.stream().filter(event -> event.pMsg == original.pMsg).toList());
            worker.expire(original.pMsg, lifecycle.pending);
            worker.processQueued();
            assertThat(lifecycle.coordinator.selectToRouter(2)).isEqualTo(1);
            var selected = lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            assertThat(selected.sources()).hasSize(2).contains(duplicateSource);
            assertThat(selected.message().body).isEqualTo("first");
            lifecycle.coordinator.discard(selected.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
            selected.sources().forEach(source -> assertThat(lifecycle.pending.find(source)).isEmpty());
            worker.handleIngressMessages(raw.stream().filter(event -> event.pMsg == duplicate.pMsg).toList());
            assertThat(worker.getInEventQueue()).isEmpty();
        }
    }

    @Test
    void replayingProcessedRawEventsDoesNotReassembleOrAcknowledgeThemAgain() throws Exception {
        try (var lifecycle = new OutboundIngressFixture(2); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            worker.enqueueIn(submission("0500037F0201", "one", 1));
            worker.enqueueIn(submission("0500037F0202", "two", 2));
            var raw = worker.queued();
            worker.handleIngressMessages(raw);
            worker.handleIngressMessages(raw);
            assertThat(worker.getInEventQueue()).hasSize(1);
            worker.processQueued();
            assertThat(lifecycle.coordinator.selectToRouter(2)).isEqualTo(1);
            var selected = lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            assertThat(selected.message().body).isEqualTo("onetwo");
            assertThat(selected.sources()).hasSize(2);
            assertThat(worker.responses).hasSize(2);
        }
    }

    @Test
    void expiryDoesNotClaimAnAcceptedPartStillWaitingInTheIngressQueue() throws Exception {
        try (var lifecycle = new OutboundIngressFixture(2); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            var first = submission("0500037F0201", "first", 1);
            var second = submission("0500037F0202", "second", 2);
            worker.enqueueIn(first);
            worker.processQueued();
            worker.enqueueIn(second);
            worker.expire(first.pMsg, lifecycle.pending);
            var events = worker.queued();
            var unprocessed = events.stream().filter(event -> event.submitSm != null).findFirst().orElseThrow();
            var expired = events.stream().filter(event -> event.submitSm == null).findFirst().orElseThrow();
            assertThat(expired.sourceIds).doesNotContainAnyElementsOf(unprocessed.sourceIds);
            worker.handleIngressMessages(List.of(expired));
            assertThat(lifecycle.coordinator.selectToRouter(2)).isEqualTo(1);
            assertThat(lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow().message().body).isEqualTo("first");
            worker.handleIngressMessages(List.of(unprocessed));
            assertThat(lifecycle.coordinator.selectToRouter(2)).isZero();
            worker.expire(second.pMsg, lifecycle.pending);
            worker.processQueued();
            assertThat(lifecycle.coordinator.selectToRouter(2)).isEqualTo(1);
            assertThat(lifecycle.coordinator.takeForRouting(Duration.ZERO).orElseThrow().message().body).isEqualTo("second");
            assertThat(worker.responses).hasSize(2);
        }
    }

    @Test
    void capacityAndShutdownStartRejectBeforeSuccessAndNeverFallBackToLegacyQueue() {
        try (var lifecycle = new OutboundIngressFixture(1); var worker = new TestWorker()) {
            worker.setIngressCoordinator(lifecycle.coordinator);
            worker.enqueueIn(submission("0500037F0201", "held", 1));
            worker.enqueueIn(submission("0500037F0202", "full", 2));
            lifecycle.coordinator.beginShutdown();
            worker.enqueueIn(submission(null, "unavailable", 3));
            assertThat(worker.responses).extracting(SubmitSmResp::getCommandStatus)
                    .containsExactly(SmppConstants.STATUS_OK, SmppConstants.STATUS_THROTTLED, SmppConstants.STATUS_SYSERR);
            assertThat(worker.getInEventQueue()).hasSize(1);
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

        private List<InEvent<StandardMessage>> queued() {
            var events = new ArrayList<InEvent<StandardMessage>>();
            getInEventQueue().drainTo(events);
            return events;
        }

        private void processQueued() {
            handleIngressMessages(queued());
        }

        private void expire(StandardMessage part, PendingMessageStore<StandardMessage> pending) {
            var membership = pending.findMultipart(new SourceId(UUID.fromString(part.serial))).orElseThrow();
            messagePartsHandler.new DelayedMessagePartsTask(membership.groupId().toString()).call();
        }

        @Override
        public void close() {
            messagePartsHandler.stop();
            scheduler.shutdownNow();
        }
    }
}
