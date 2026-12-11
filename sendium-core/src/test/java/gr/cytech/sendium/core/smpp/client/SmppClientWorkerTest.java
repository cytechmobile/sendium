package gr.cytech.sendium.core.smpp.client;

import com.cloudhopper.commons.charset.CharsetUtil;
import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.PduAsyncResponse;
import com.cloudhopper.smpp.pdu.DeliverSm;
import com.cloudhopper.smpp.pdu.GenericNack;
import com.cloudhopper.smpp.pdu.PduResponse;
import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.tlv.Tlv;
import com.cloudhopper.smpp.type.Address;
import com.google.common.util.concurrent.RateLimiter;
import gr.cytech.sendium.conf.PropertyChangeListener;
import gr.cytech.sendium.conf.SendiumConfigurationProvider;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.queue.QueueProvider;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import gr.cytech.sendium.core.worker.ClientDlr;
import gr.cytech.sendium.core.worker.ClientMo;
import gr.cytech.sendium.core.worker.DlrStorageException;
import gr.cytech.sendium.core.worker.ForwardMoService;
import gr.cytech.sendium.core.worker.MemoryProviderCorrelationMap;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Key;
import gr.cytech.sendium.core.worker.Tracker;
import gr.cytech.sendium.external.WorkerResourceProvider;
import gr.cytech.sendium.routing.StandardOutboundDispatch;
import gr.cytech.sendium.routing.StandardRoutingManager;
import gr.cytech.sendium.routing.RoutingLookupResult;
import gr.cytech.sendium.routing.RoutingFileParser;
import jakarta.enterprise.inject.Vetoed;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.ManagedContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import utils.OutboundIngressFixture;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SmppClientWorkerTest {
    private final SimpleMeterRegistry metricRegistry = new SimpleMeterRegistry();
    private final ProviderRequestMetrics providerMetrics = new ProviderRequestMetrics(metricRegistry);

    @AfterEach
    void closeMetricRegistry() {
        metricRegistry.close();
    }

    private double attempts(TestSmppClientWorker worker, String kind) {
        return metricRegistry.get("sendium.sms.provider.attempts").tag("provider", worker.getFullName())
                .tag("kind", kind).counter().count();
    }

    private double inFlight(TestSmppClientWorker worker) {
        return metricRegistry.get("sendium.sms.provider.in.flight").tag("provider", worker.getFullName()).gauge().value();
    }

    private long responses(TestSmppClientWorker worker, String result) {
        return metricRegistry.get("sendium.sms.provider.response").tag("provider", worker.getFullName())
                .tag("result", result).timer().count();
    }

    @Test
    void idleLegacyPollingDoesNotAcquireSendPermits() {
        var worker = new LegacyRateWorker();
        int[] polls = {0};
        var queue = new Queue<StandardMessage>() {
            @Override
            public StandardMessage dequeue(long timeout) {
                if (++polls[0] == 3) {
                    worker.keepOnRunning = false;
                }
                return null;
            }
        };
        worker.useQueue(queue);

        worker.new Worker(0).run();

        assertThat(polls[0]).isEqualTo(3);
        assertThat(worker.permits).isZero();
        assertThat(worker.legacySends).isZero();
    }

    @Test
    void shutdownDuringRateAcquisitionReturnsTheTakenLegacyMessage() throws Exception {
        var worker = new LegacyRateWorker();
        var queue = new Queue<StandardMessage>();
        var message = messageWithNetwork();
        queue.enqueue(message);
        worker.useQueue(queue);
        worker.afterPermit = () -> worker.keepOnRunning = false;

        worker.new Worker(0).run();

        assertThat(worker.permits).isEqualTo(1);
        assertThat(worker.legacySends).isZero();
        assertThat(queue.dequeue(0)).isSameAs(message);
        assertThat(queue.isEmpty()).isTrue();
    }

    @Test
    void shutdownDuringDequeueReturnsTheMessageWithoutAcquiringAPermit() throws Exception {
        var worker = new LegacyRateWorker();
        var queue = new Queue<StandardMessage>() {
            @Override
            public StandardMessage dequeue(long timeout) throws InterruptedException {
                var message = super.dequeue(timeout);
                worker.keepOnRunning = false;
                return message;
            }
        };
        var message = messageWithNetwork();
        queue.enqueue(message);
        worker.useQueue(queue);

        worker.new Worker(0).run();

        assertThat(worker.permits).isZero();
        assertThat(worker.legacySends).isZero();
        assertThat(queue.dequeue(0)).isSameAs(message);
        assertThat(queue.isEmpty()).isTrue();
    }

    @Test
    void legacyAndCoordinatedMessagesShareTheConfiguredWorkerRateLimit() throws Exception {
        var worker = new LegacyRateWorker();
        var limiter = mock(RateLimiter.class);
        var queue = new Queue<StandardMessage>();
        queue.enqueue(messageWithNetwork());
        worker.useQueue(queue);
        var container = mock(ArcContainer.class);
        when(container.requestContext()).thenReturn(mock(ManagedContext.class));
        try (var limiterFactory = mockStatic(RateLimiter.class); var arc = mockStatic(Arc.class)) {
            limiterFactory.when(() -> RateLimiter.create(2.0)).thenReturn(limiter);
            arc.when(Arc::container).thenReturn(container);
            worker.configureRate(2);
            worker.new Worker(0).run();
            assertThat(worker.legacySends).isEqualTo(1);
            assertThat(worker.permits).isEqualTo(1);
            verify(limiter).acquire();
            worker.keepOnRunning = true;

            for (int i = 0; i < 2; i++) {
                worker.submitPreparedCoordinated(messageWithNetwork(), (payload, policy) -> {
                    throw new AssertionError("Successful submission must not schedule a retry");
                });
            }

            // Verify shared gating directly: a real burst-permitting limiter cannot promise a fixed send interval.
            limiterFactory.verify(() -> RateLimiter.create(2.0), times(1));
            verify(limiter, times(3)).acquire();
            assertThat(worker.permits).isEqualTo(3);
            assertThat(worker.coordinatedSends).isEqualTo(2);
            assertThat(worker.getTransactionsPerSecond()).isEqualTo(2);
        }
    }

    @Test
    void heldSourcesCopiedRouteRejectionMultipartReroutingAndHandoffRetryRemainOwnedThroughShutdown() throws Exception {
        try (var fixture = new OutboundIngressFixture(2)) {
            var first = new TestSmppClientWorker(new TestConfigurationProvider(Map.of(
                    "status.retry.router", Integer.toString(SmppConstants.STATUS_INVDSTADR))), new Queue<>(), new CapturingTracker());
            var second = spy(new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker()));
            when(second.getFullName()).thenReturn("smppclient.second");
            var routing = new LifecycleRouting(java.util.List.of(first, second));
            routing.use("+" + first.getFullName() + "::default:");
            try (var dispatch = new StandardOutboundDispatch(fixture.coordinator, routing)) {
                var firstSource = new SourceId(UUID.randomUUID());
                var secondSource = new SourceId(UUID.randomUUID());
                var firstPart = messageWithNetwork();
                firstPart.serial = firstSource.value().toString();
                firstPart.body = "a".repeat(100);
                var secondPart = messageWithNetwork();
                secondPart.serial = secondSource.value().toString();
                secondPart.body = "a".repeat(100);
                fixture.coordinator.acceptHeld(firstSource, firstPart);
                fixture.coordinator.acceptHeld(secondSource, secondPart);
                assertThat(fixture.coordinator.selectToRouter(2)).isZero();
                var prepared = messageWithNetwork();
                prepared.serial = firstPart.serial;
                prepared.body = firstPart.body + secondPart.body;
                prepared.reassembledParts = new java.util.ArrayList<>(java.util.List.of(firstPart.serial, secondPart.serial));
                fixture.coordinator.makeHeldReady(Set.of(firstSource, secondSource), prepared);
                assertThat(fixture.coordinator.selectToRouter(2)).isEqualTo(1);
                var selected = fixture.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                assertThatThrownBy(() -> dispatch.routeSelected(selected))
                        .isInstanceOfSatisfying(OutboundStorageException.class, failure ->
                                assertThat(failure.reason()).isEqualTo(OutboundStorageException.Reason.UNSUPPORTED));
                assertThat(first.coordinatedRequests).isEmpty();
                assertThat(dispatch.takeForProvider(first.getFullName(), Duration.ZERO)).isEmpty();

                routing.use(first.getFullName() + "::default:");
                var returned = fixture.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                assertThat(returned.id()).isEqualTo(selected.id());
                dispatch.routeSelected(returned);
                var parent = dispatch.takeForProvider(first.getFullName(), Duration.ZERO).orElseThrow();
                var execution = dispatch.submitToProvider(parent, first);
                first.awaitRequests(2);
                routing.use(second.getFullName() + "::default:");
                dispatch.beginShutdown();
                assertThat(dispatch.awaitProviderDrain(Duration.ZERO)).isFalse();
                respond(handler(first), first.coordinatedRequests.getFirst(), SmppConstants.STATUS_INVDSTADR);
                second.awaitRequests(2);
                assertThat(parent.destination()).isEqualTo(first.getFullName());
                assertThat(execution.attempts()).extracting(StandardOutboundDispatch.AttemptSnapshot::destination)
                        .containsExactly(first.getFullName(), second.getFullName());

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (execution.attempts().getLast().state() != StandardOutboundDispatch.AttemptState.AWAITING_COMPLETION
                        && System.nanoTime() < deadline) {
                    TimeUnit.MILLISECONDS.sleep(1);
                }
                assertThat(execution.attempts().getLast().state()).isEqualTo(StandardOutboundDispatch.AttemptState.AWAITING_COMPLETION);
                second.failCoordinatedHandoff = true;
                second.coordinatedRequests.forEach(request -> respond(handler(second), request, SmppConstants.STATUS_OK));
                respond(handler(first), first.coordinatedRequests.getLast(), SmppConstants.STATUS_OK);
                assertThat(execution.completion().toCompletableFuture()).isNotDone();
                assertThat(dispatch.awaitProviderDrain(Duration.ZERO)).isFalse();
                assertThat(fixture.pending.find(firstSource).orElseThrow().body).isEqualTo(firstPart.body);
                assertThat(fixture.pending.find(secondSource)).isPresent();
                assertThatThrownBy(dispatch::close).isInstanceOf(IllegalStateException.class);

                second.failCoordinatedHandoff = false;
                execution.retryPendingHandoffs();
                execution.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertThat(dispatch.awaitProviderDrain(Duration.ofSeconds(1))).isTrue();
                assertThat(fixture.pending.find(firstSource)).isEmpty();
                assertThat(fixture.pending.find(secondSource)).isEmpty();
                assertThat(first.coordinatedRequests).hasSize(2);
                assertThat(second.coordinatedRequests).hasSize(2);
                int handoffs = second.coordinatedHandoffs;
                respond(handler(second), second.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
                assertThat(second.coordinatedHandoffs).isEqualTo(handoffs);
                assertThat(first.getRouterQueue().isEmpty()).isTrue();
                assertThat(second.getRouterQueue().isEmpty()).isTrue();
            }
        }
    }

    @Test
    void workerSlotAndRateGatePreventConcurrentPreparationAndEarlySending() throws Exception {
        var scheduler = new ScheduledThreadPoolExecutor(2);
        var rateGate = new CompletableFuture<Void>();
        try (var fixture = new OutboundIngressFixture(2);
             var dispatch = new StandardOutboundDispatch(fixture.coordinator, mock(StandardRoutingManager.class), scheduler)) {
            var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
            worker.rateGate = rateGate;
            var executions = new java.util.ArrayList<StandardOutboundDispatch.ProviderExecution>();
            for (int index = 0; index < 2; index++) {
                var message = messageWithNetwork();
                message.body = "hello";
                fixture.coordinator.accept(new SourceId(UUID.randomUUID()), message);
            }
            fixture.coordinator.selectToRouter(2);
            for (int index = 0; index < 2; index++) {
                var selected = fixture.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                fixture.coordinator.recordToRouted(selected, new Destination<>(worker.getFullName(), selected.message()));
                executions.add(dispatch.submitToProvider(
                        fixture.coordinator.takeFromRouted(worker.getFullName(), Duration.ZERO).orElseThrow(), worker));
            }
            assertThat(worker.rateEntered.await(5, TimeUnit.SECONDS)).isTrue();
            scheduler.submit(() -> { }).get(5, TimeUnit.SECONDS);
            assertThat(worker.rateChecks).isEqualTo(1);
            assertThat(worker.preparations).isZero();
            assertThat(worker.coordinatedRequests).isEmpty();
            rateGate.complete(null);
            worker.awaitRequests(2);
            worker.coordinatedRequests.forEach(request -> respond(handler(worker), request, SmppConstants.STATUS_OK));
            for (var execution : executions) {
                execution.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
            assertThat(worker.rateChecks).isEqualTo(2);
            assertThat(worker.preparations).isEqualTo(2);
        } finally {
            rateGate.complete(null);
            scheduler.shutdownNow();
        }
    }

    @Test
    void busyWorkerDrainsItsFifoWithoutContentionTimersOrWaitingForProviderResponses() throws Exception {
        var delayedTasks = new AtomicInteger();
        var scheduler = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
                if (delay > 0) {
                    delayedTasks.incrementAndGet();
                    return super.schedule(task, 1, TimeUnit.DAYS);
                }
                return super.schedule(task, delay, unit);
            }
        };
        var rateGate = new CompletableFuture<Void>();
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        worker.rateGate = rateGate;
        int count = 256;
        try (var fixture = new OutboundIngressFixture(count);
             var dispatch = new StandardOutboundDispatch(fixture.coordinator, mock(StandardRoutingManager.class), scheduler)) {
            var executions = new java.util.ArrayList<StandardOutboundDispatch.ProviderExecution>();
            var messages = new java.util.ArrayList<String>();
            for (int i = 0; i < count; i++) {
                var message = messageWithNetwork();
                message.body = "message-" + i;
                messages.add(message.body);
                fixture.coordinator.accept(new SourceId(UUID.randomUUID()), message);
            }
            fixture.coordinator.selectToRouter(count);
            for (int i = 0; i < count; i++) {
                var selected = fixture.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                fixture.coordinator.recordToRouted(selected, new Destination<>(worker.getFullName(), selected.message()));
                executions.add(dispatch.submitToProvider(
                        fixture.coordinator.takeFromRouted(worker.getFullName(), Duration.ZERO).orElseThrow(), worker));
            }
            assertThat(worker.rateEntered.await(5, TimeUnit.SECONDS)).isTrue();
            scheduler.submit(() -> { }).get(5, TimeUnit.SECONDS);
            assertThat(worker.rateChecks).isEqualTo(1);
            assertThat(delayedTasks).hasValue(0);
            dispatch.beginShutdown();
            rateGate.complete(null);
            worker.awaitRequests(count);
            assertThat(worker.coordinatedRequests).extracting(request ->
                    CharsetUtil.decode(request.getShortMessage(), CharsetUtil.NAME_GSM)).containsExactlyElementsOf(messages);
            assertThat(delayedTasks).hasValue(0);
            // Preparation slots are released before provider responses/handoffs, preserving the SMPP window.
            assertThat(executions).allSatisfy(execution -> assertThat(execution.isCompletedSuccessfully()).isFalse());
            worker.coordinatedRequests.forEach(request -> respond(handler(worker), request, SmppConstants.STATUS_OK));
            assertThat(dispatch.awaitProviderDrain(Duration.ofSeconds(5))).isTrue();
            assertThat(executions).allSatisfy(execution -> assertThat(execution.isCompletedSuccessfully()).isTrue());
        } finally {
            rateGate.complete(null);
            scheduler.shutdownNow();
        }
    }

    @Test
    void pausedWorkerSharesOneWakeupAcrossItsBacklogAndResumesDuringDrain() throws Exception {
        var wakeups = new java.util.concurrent.CopyOnWriteArrayList<Runnable>();
        var scheduler = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
                if (delay > 0) {
                    wakeups.add(task);
                    return super.schedule(task, 1, TimeUnit.DAYS);
                }
                return super.schedule(task, delay, unit);
            }
        };
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        worker.testPaused = true;
        try (var fixture = new OutboundIngressFixture(16);
             var dispatch = new StandardOutboundDispatch(fixture.coordinator, mock(StandardRoutingManager.class), scheduler)) {
            for (int i = 0; i < 16; i++) {
                submitOwned(dispatch, fixture, worker);
            }
            scheduler.submit(() -> { }).get(5, TimeUnit.SECONDS);
            assertThat(wakeups).hasSize(1);
            assertThat(worker.preparations).isZero();
            dispatch.beginShutdown();
            worker.testPaused = false;
            wakeups.getFirst().run();
            worker.awaitRequests(16);
            worker.coordinatedRequests.forEach(request -> respond(handler(worker), request, SmppConstants.STATUS_OK));
            assertThat(dispatch.awaitProviderDrain(Duration.ofSeconds(5))).isTrue();
            assertThat(wakeups).hasSize(1);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void blockedWorkerUsesItsConfiguredSlotsWithoutBlockingOtherDestinationsOrTimers() throws Exception {
        var scheduler = new ScheduledThreadPoolExecutor(1);
        var rateGate = new CompletableFuture<Void>();
        var blocked = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        blocked.threadCount = 3;
        blocked.rateGate = rateGate;
        blocked.rateEntered = new CountDownLatch(3);
        var healthy = spy(new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker()));
        when(healthy.getFullName()).thenReturn("smppclient.healthy");
        try (var fixture = new OutboundIngressFixture(5)) {
            var dispatch = new StandardOutboundDispatch(fixture.coordinator, mock(StandardRoutingManager.class), scheduler);
            var executions = new java.util.ArrayList<StandardOutboundDispatch.ProviderExecution>();
            try {
                for (int i = 0; i < 4; i++) {
                    executions.add(submitOwned(dispatch, fixture, blocked));
                }
                assertThat(blocked.rateEntered.await(5, TimeUnit.SECONDS)).isTrue();
                scheduler.submit(() -> { }).get(5, TimeUnit.SECONDS);
                assertThat(blocked.rateChecks).isEqualTo(3);
                assertThat(blocked.rateThreads).hasSize(3);
                assertThat(blocked.coordinatedRequests).isEmpty();

                var healthyExecution = submitOwned(dispatch, fixture, healthy);
                healthy.awaitRequests(1);
                respond(handler(healthy), healthy.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
                healthyExecution.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertThat(blocked.rateChecks).isEqualTo(3);
                executions.forEach(execution -> assertThat(execution.completion().toCompletableFuture()).isNotDone());

                dispatch.beginShutdown();
                assertThat(dispatch.awaitProviderDrain(Duration.ZERO)).isFalse();
                assertThatThrownBy(dispatch::close).isInstanceOf(IllegalStateException.class);
                rateGate.complete(null);
                blocked.awaitRequests(4);
                blocked.coordinatedRequests.forEach(request -> respond(handler(blocked), request, SmppConstants.STATUS_OK));
                for (var execution : executions) {
                    execution.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
                }
                assertThat(blocked.rateChecks).isEqualTo(4);
                assertThat(dispatch.awaitProviderDrain(Duration.ofSeconds(1))).isTrue();
            } finally {
                rateGate.complete(null);
                dispatch.close();
            }
            for (Thread thread : blocked.rateThreads) {
                thread.join(Duration.ofSeconds(5));
                assertThat(thread.isAlive()).isFalse();
            }
            for (Thread thread : healthy.rateThreads) {
                thread.join(Duration.ofSeconds(5));
                assertThat(thread.isAlive()).isFalse();
            }
            assertThat(scheduler.isShutdown()).isFalse();
        } finally {
            rateGate.complete(null);
            scheduler.shutdownNow();
        }
    }

    @Test
    void transitionMaintenanceRetiresStoppedWorkerPoolAndReplacementUsesItsOwnPool() throws Exception {
        var stopped = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        var replacement = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        try (var fixture = new OutboundIngressFixture(1);
             var dispatch = new StandardOutboundDispatch(fixture.coordinator, mock(StandardRoutingManager.class))) {
            var first = submitOwned(dispatch, fixture, stopped);
            stopped.awaitRequests(1);
            respond(handler(stopped), stopped.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
            first.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);

            stopped.keepOnRunning = false;
            dispatch.retryRoutingTransitions();
            for (Thread thread : stopped.rateThreads) {
                thread.join(Duration.ofSeconds(5));
                assertThat(thread.isAlive()).isFalse();
            }

            var second = submitOwned(dispatch, fixture, replacement);
            replacement.awaitRequests(1);
            respond(handler(replacement), replacement.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
            second.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(stopped.coordinatedRequests).hasSize(1);
            assertThat(replacement.rateThreads).doesNotContainAnyElementsOf(stopped.rateThreads);
        }
        for (Thread thread : replacement.rateThreads) {
            thread.join(Duration.ofSeconds(5));
            assertThat(thread.isAlive()).isFalse();
        }
    }

    private static StandardOutboundDispatch.ProviderExecution submitOwned(StandardOutboundDispatch dispatch,
            OutboundIngressFixture fixture, TestSmppClientWorker worker) throws Exception {
        var message = messageWithNetwork();
        message.body = "hello";
        fixture.coordinator.accept(new SourceId(UUID.randomUUID()), message);
        fixture.coordinator.selectToRouter(1);
        var selected = fixture.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
        fixture.coordinator.recordToRouted(selected, new Destination<>(worker.getFullName(), selected.message()));
        return dispatch.submitToProvider(
                fixture.coordinator.takeFromRouted(worker.getFullName(), Duration.ZERO).orElseThrow(), worker);
    }

    @Test
    void failedRetryLookupCanResumeWithoutLosingParentOrRepeatingOriginalSubmission() throws Exception {
        var scheduler = new ScheduledThreadPoolExecutor(1);
        try (var fixture = new OutboundIngressFixture(1)) {
            var worker = new TestSmppClientWorker(new TestConfigurationProvider(Map.of(
                    "status.retry.router", Integer.toString(SmppConstants.STATUS_INVDSTADR))), new Queue<>(), new CapturingTracker());
            var routing = mock(StandardRoutingManager.class);
            var lookupTried = new CountDownLatch(1);
            when(routing.lookupForLifecycle(org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
                lookupTried.countDown();
                throw new IllegalStateException("routing temporarily unavailable");
            });
            try (var dispatch = new StandardOutboundDispatch(fixture.coordinator, routing, scheduler)) {
                var message = messageWithNetwork();
                message.body = "hello";
                SourceId source = new SourceId(UUID.randomUUID());
                fixture.coordinator.accept(source, message);
                fixture.coordinator.selectToRouter(1);
                var selected = fixture.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                fixture.coordinator.recordToRouted(selected, new Destination<>(worker.getFullName(), selected.message()));
                var work = fixture.coordinator.takeFromRouted(worker.getFullName(), Duration.ZERO).orElseThrow();
                var execution = dispatch.submitToProvider(work, worker);
                worker.awaitRequests(1);
                dispatch.beginShutdown();
                assertThat(dispatch.awaitProviderDrain(Duration.ZERO)).isFalse();
                assertThatThrownBy(() -> dispatch.submitToProvider(work, worker)).isInstanceOf(IllegalStateException.class);
                respond(handler(worker), worker.coordinatedRequests.getFirst(), SmppConstants.STATUS_INVDSTADR);
                assertThat(lookupTried.await(5, TimeUnit.SECONDS)).isTrue();
                scheduler.submit(() -> { }).get(5, TimeUnit.SECONDS);
                assertThat(execution.attempts().getLast().state()).isEqualTo(StandardOutboundDispatch.AttemptState.FAILED);
                assertThat(execution.attempts().getLast().failure()).isInstanceOf(IllegalStateException.class);
                assertThat(execution.completion().toCompletableFuture()).isNotDone();
                assertThat(fixture.pending.find(source)).isPresent();
                org.mockito.Mockito.doReturn(new RoutingLookupResult(java.util.List.of(worker), true))
                        .when(routing).lookupForLifecycle(org.mockito.ArgumentMatchers.any());
                execution.retryPendingHandoffs();
                worker.awaitRequests(2);
                respond(handler(worker), worker.coordinatedRequests.getLast(), SmppConstants.STATUS_OK);
                execution.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertThat(dispatch.awaitProviderDrain(Duration.ofSeconds(1))).isTrue();
                assertThat(worker.coordinatedRequests).hasSize(2);
                assertThat(fixture.pending.find(source)).isEmpty();
            }
            assertThat(scheduler.isShutdown()).isFalse();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void preparedSubmissionMapsCharactersBeforeProviderRequestGeneration() throws Exception {
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        worker.mapCharacters = true;
        var message = messageWithNetwork();
        message.body = "aaa";
        var submission = worker.submitPreparedCoordinated(message, (payload, policy) -> {
            throw new AssertionError("No retry expected");
        });
        assertThat(CharsetUtil.decode(worker.coordinatedRequests.getFirst().getShortMessage(), CharsetUtil.NAME_GSM))
                .isEqualTo("bbb");
        respond(handler(worker), worker.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
        submission.completion().toCompletableFuture().join();
    }

    @Test
    void beforeProcessingDropCompletesWithoutSendingToProvider() throws Exception {
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        worker.bindProviderMetrics(providerMetrics);
        worker.preparationStatus = gr.cytech.sendium.external.filter.FilterStatusCodes.DROP;
        var submission = worker.submitPreparedCoordinated(messageWithNetwork(), (payload, policy) -> {
            throw new AssertionError("Dropped message must not retry");
        });
        submission.completion().toCompletableFuture().join();
        assertThat(worker.coordinatedRequests).isEmpty();
        assertThat(worker.coordinatedHandoffs).isZero();
        assertThat(metricRegistry.getMeters()).isEmpty();
    }

    @Test
    void preparationReenqueueWithoutRouterRetainsOwnershipInSameWorkerReplacement() throws Exception {
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), null, new CapturingTracker());
        worker.preparationStatus = gr.cytech.sendium.external.filter.FilterStatusCodes.REENQUEUE;
        var replacement = new CompletableFuture<Void>();
        var retried = new java.util.ArrayList<StandardMessage>();
        var original = messageWithNetwork();
        var submission = worker.submitPreparedCoordinated(original, (payload, policy) -> {
            assertThat(policy).isEqualTo(SmppClientWorker.NackHandlePolicy.RETRY_WORKER);
            retried.add(payload);
            return replacement;
        });
        assertThat(retried).containsExactly(original);
        assertThat(worker.coordinatedRequests).isEmpty();
        assertThat(submission.completion().toCompletableFuture()).isNotDone();
        replacement.complete(null);
        submission.completion().toCompletableFuture().join();
    }

    @Test
    void routerRetryTracksAnotherProviderWhileOriginalMultipartRequestIsOutstanding() throws Exception {
        try (var fixture = new OutboundIngressFixture(1)) {
            var first = new TestSmppClientWorker(new TestConfigurationProvider(Map.of(
                    "status.retry.router", Integer.toString(SmppConstants.STATUS_INVDSTADR))), new Queue<>(), new CapturingTracker());
            var second = spy(new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker()));
            when(second.getFullName()).thenReturn("smppclient.second");
            var routing = mock(StandardRoutingManager.class);
            when(routing.lookupForLifecycle(org.mockito.ArgumentMatchers.any())).thenReturn(
                    new RoutingLookupResult(java.util.List.of(second), true));
            try (var retryDispatch = new StandardOutboundDispatch(fixture.coordinator, routing)) {
                SourceId source = new SourceId(UUID.randomUUID());
                var message = messageWithNetwork();
                message.body = "a".repeat(200);
                fixture.coordinator.accept(source, message);
                fixture.coordinator.selectToRouter(1);
                var selected = fixture.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                fixture.coordinator.recordToRouted(selected, new Destination<>(first.getFullName(), selected.message()));
                var parent = fixture.coordinator.takeFromRouted(first.getFullName(), Duration.ZERO).orElseThrow();
                var execution = retryDispatch.submitToProvider(parent, first);
                first.awaitRequests(2);
                respond(handler(first), first.coordinatedRequests.getFirst(), SmppConstants.STATUS_INVDSTADR);
                second.awaitRequests(2);
                assertThat(parent.destination()).isEqualTo(first.getFullName());
                assertThat(execution.attempts()).extracting(StandardOutboundDispatch.AttemptSnapshot::destination)
                        .containsExactly(first.getFullName(), second.getFullName());
                second.coordinatedRequests.forEach(request -> respond(handler(second), request, SmppConstants.STATUS_OK));
                assertThat(execution.completion().toCompletableFuture()).isNotDone();
                assertThat(fixture.pending.find(source)).isPresent();
                respond(handler(first), first.coordinatedRequests.getLast(), SmppConstants.STATUS_OK);
                execution.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertThat(fixture.pending.find(source)).isEmpty();
                assertThat(first.preparations).isEqualTo(1);
                assertThat(second.preparations).isEqualTo(1);
                assertThat(first.rateChecks).isEqualTo(1);
                assertThat(second.rateChecks).isEqualTo(1);
                assertThat(first.getRouterQueue().isEmpty()).isTrue();
                assertThat(second.getRouterQueue().isEmpty()).isTrue();
            }
        }
    }

    @Test
    void pausedAttemptWaitsWithoutSendingAndPreparesAfterResume() throws Exception {
        try (var fixture = new OutboundIngressFixture(1);
             var dispatch = new StandardOutboundDispatch(fixture.coordinator, mock(StandardRoutingManager.class))) {
            var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
            worker.testPaused = true;
            SourceId source = new SourceId(UUID.randomUUID());
            fixture.coordinator.accept(source, messageWithNetwork());
            fixture.coordinator.selectToRouter(1);
            var selected = fixture.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            selected.message().body = "hello";
            fixture.coordinator.recordToRouted(selected, new Destination<>(worker.getFullName(), selected.message()));
            var work = fixture.coordinator.takeFromRouted(worker.getFullName(), Duration.ZERO).orElseThrow();
            var execution = dispatch.submitToProvider(work, worker);
            assertThat(worker.pauseChecked.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(worker.coordinatedRequests).isEmpty();
            assertThat(worker.preparations).isZero();
            assertThat(fixture.pending.find(source)).isPresent();
            worker.testPaused = false;
            worker.awaitRequests(1);
            respond(handler(worker), worker.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
            execution.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(worker.preparations).isEqualTo(1);
            assertThat(worker.rateChecks).isEqualTo(1);
        }
    }

    @Test
    void firstSendFailureAbortsRemainingSubmitsAndRetriesOriginalPayload() throws Exception {
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        worker.bindProviderMetrics(providerMetrics);
        worker.failSendNumber = 1;
        var message = messageWithNetwork();
        message.body = "a".repeat(200);
        var replacement = new CompletableFuture<Void>();
        var retries = new java.util.ArrayList<StandardMessage>();
        var submission = worker.submitCoordinated(message, (payload, policy) -> {
            retries.add(payload);
            return replacement;
        });
        assertThat(worker.coordinatedRequests).hasSize(1);
        assertThat(attempts(worker, "initial")).isEqualTo(1);
        assertThat(inFlight(worker)).isZero();
        assertThat(responses(worker, "transport_error")).isEqualTo(1);
        assertThat(retries).containsExactly(message);
        assertThat(submission.completion().toCompletableFuture()).isNotDone();
        replacement.complete(null);
        submission.completion().toCompletableFuture().join();
    }

    @Test
    void coordinatedAcceptanceWaitsForAsynchronousTrackerHandoff() throws Exception {
        var accepted = new CompletableFuture<Void>();
        var tracker = new CapturingTracker() {
            @Override
            public CompletionStage<Void> handoffProviderAccepted(String hash, StandardMessage message, String providerId) {
                return accepted;
            }
        };
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), tracker);
        worker.bindProviderMetrics(providerMetrics);
        worker.realCoordinatedHandoff = true;
        var message = messageWithNetwork();
        message.body = "hello";
        var submission = worker.submitCoordinated(message, (payload, policy) -> {
            throw new AssertionError("No retry expected");
        });
        respond(handler(worker), worker.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
        assertThat(submission.completion().toCompletableFuture()).isNotDone();
        assertThat(inFlight(worker)).isZero();
        assertThat(responses(worker, "accepted")).isEqualTo(1);
        accepted.complete(null);
        submission.completion().toCompletableFuture().join();
    }

    @Test
    void replacementWorkerSharesOutstandingProviderStateWithTheOriginalWorker() throws Exception {
        var original = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        var replacement = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        original.bindProviderMetrics(providerMetrics);
        replacement.bindProviderMetrics(providerMetrics);
        assertThat(replacement.getFullName()).isEqualTo(original.getFullName());
        var message = messageWithNetwork();
        message.body = "hello";
        original.submitCoordinated(message, (payload, policy) -> CompletableFuture.completedStage(null));
        replacement.submitCoordinated(message, (payload, policy) -> CompletableFuture.completedStage(null), true);
        assertThat(inFlight(original)).isEqualTo(2);
        respond(handler(original), original.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
        assertThat(inFlight(replacement)).isEqualTo(1);
        respond(handler(replacement), replacement.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
        assertThat(inFlight(original)).isZero();
        assertThat(attempts(original, "initial")).isEqualTo(1);
        assertThat(attempts(original, "retry")).isEqualTo(1);
    }

    @Test
    void coordinatedMalformedResponseIsNotCountedAsProviderRejection() throws Exception {
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        worker.bindProviderMetrics(providerMetrics);
        var message = messageWithNetwork();
        message.body = "hello";
        worker.submitCoordinated(message, (payload, policy) -> CompletableFuture.completedStage(null));
        var response = new GenericNack();
        response.setCommandStatus(SmppConstants.STATUS_UNKNOWNERR);
        var async = mock(PduAsyncResponse.class);
        when(async.getRequest()).thenReturn(worker.coordinatedRequests.getFirst());
        when(async.getResponse()).thenReturn(response);
        handler(worker).fireExpectedPduResponseReceived(async);
        assertThat(inFlight(worker)).isZero();
        assertThat(responses(worker, "protocol_error")).isEqualTo(1);
        assertThat(responses(worker, "rejected")).isZero();
    }

    @Test
    void coordinatedExpiryGoesThroughFailurePolicyWithoutLegacyQueueInsertion() throws Exception {
        var routerQueue = new Queue<StandardMessage>();
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), routerQueue, new CapturingTracker());
        worker.bindProviderMetrics(providerMetrics);
        var message = messageWithNetwork();
        message.body = "hello";
        var retried = new java.util.ArrayList<StandardMessage>();
        var replacement = new CompletableFuture<Void>();
        var submission = worker.submitCoordinated(message, (payload, policy) -> {
            retried.add(payload);
            return replacement;
        });
        handler(worker).firePduRequestExpired(worker.coordinatedRequests.getFirst());
        assertThat(inFlight(worker)).isZero();
        assertThat(responses(worker, "timeout")).isEqualTo(1);
        assertThat(responses(worker, "rejected")).isZero();
        assertThat(retried).containsExactly(message);
        assertThat(routerQueue.isEmpty()).isTrue();
        assertThat(submission.completion().toCompletableFuture()).isNotDone();
        replacement.complete(null);
        submission.completion().toCompletableFuture().join();
    }

    @Test
    void firstPartRouterRetryKeepsParentSourcesThroughOriginalAndReplacementParts() throws Exception {
        try (var fixture = new OutboundIngressFixture(1)) {
            var worker = new TestSmppClientWorker(new TestConfigurationProvider(Map.of(
                    "status.retry.router", Integer.toString(SmppConstants.STATUS_INVDSTADR))), new Queue<>(), new CapturingTracker());
            worker.bindProviderMetrics(providerMetrics);
            var message = messageWithNetwork();
            message.body = "a".repeat(200);
            SourceId source = new SourceId(UUID.randomUUID());
            fixture.coordinator.accept(source, message);
            fixture.coordinator.selectToRouter(1);
            var selected = fixture.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            fixture.coordinator.recordToRouted(selected, new Destination<>(worker.getFullName(), selected.message()));
            var work = fixture.coordinator.takeFromRouted(worker.getFullName(), Duration.ZERO).orElseThrow();
            var routing = mock(StandardRoutingManager.class);
            when(routing.lookupForLifecycle(org.mockito.ArgumentMatchers.any())).thenReturn(
                    new RoutingLookupResult(java.util.List.of(worker), true));
            var execution = new StandardOutboundDispatch(fixture.coordinator, routing).submitToProvider(work, worker);
            worker.awaitRequests(2);
            var session = handler(worker);
            worker.expectedRequests = 4;
            respond(session, worker.coordinatedRequests.getFirst(), SmppConstants.STATUS_INVDSTADR);
            assertThat(worker.requestsReady.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(worker.coordinatedRequests).hasSize(4);
            assertThat(attempts(worker, "initial")).isEqualTo(2);
            assertThat(attempts(worker, "retry")).isEqualTo(2);
            respond(session, worker.coordinatedRequests.get(2), SmppConstants.STATUS_OK);
            respond(session, worker.coordinatedRequests.get(3), SmppConstants.STATUS_OK);
            assertThat(fixture.pending.find(source)).isPresent();
            assertThat(execution.completion().toCompletableFuture()).isNotDone();
            respond(session, worker.coordinatedRequests.get(1), SmppConstants.STATUS_OK);
            execution.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(fixture.pending.find(source)).isEmpty();
            assertThat(worker.getRouterQueue().isEmpty()).isTrue();
            assertThat(inFlight(worker)).isZero();
            assertThat(responses(worker, "accepted")).isEqualTo(3);
            assertThat(responses(worker, "rejected")).isEqualTo(1);
        }
    }

    @Test
    void coordinatedSessionCallbacksCompleteRealLifecycleOnlyAfterEveryPart() throws Exception {
        try (var fixture = new OutboundIngressFixture(1)) {
            var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
            var message = messageWithNetwork();
            message.body = "a".repeat(200);
            SourceId source = new SourceId(UUID.randomUUID());
            fixture.coordinator.accept(source, message);
            fixture.coordinator.selectToRouter(1);
            var selected = fixture.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            fixture.coordinator.recordToRouted(selected, new Destination<>(worker.getFullName(), selected.message()));
            var work = fixture.coordinator.takeFromRouted(worker.getFullName(), Duration.ZERO).orElseThrow();
            var dispatch = new StandardOutboundDispatch(fixture.coordinator, mock(StandardRoutingManager.class));
            var execution = dispatch.submitToProvider(work, worker);
            worker.awaitRequests(2);
            var session = handler(worker);
            respond(session, worker.coordinatedRequests.getLast(), SmppConstants.STATUS_OK);
            assertThat(fixture.pending.find(source)).isPresent();
            assertThat(execution.completion().toCompletableFuture()).isNotDone();
            respond(session, worker.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
            execution.completion().toCompletableFuture().join();
            assertThat(fixture.pending.find(source)).isEmpty();
            respond(session, worker.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
            assertThat(worker.coordinatedHandoffs).isEqualTo(2);
        }
    }

    private static void respond(SmppClientSessionHandler handler, SubmitSm request, int status) {
        var response = request.createResponse();
        response.setCommandStatus(status);
        response.setMessageId("provider-id");
        var async = mock(PduAsyncResponse.class);
        when(async.getRequest()).thenReturn(request);
        when(async.getResponse()).thenReturn(response);
        handler.fireExpectedPduResponseReceived(async);
    }

    @Test
    void coordinatedMultipartWaitsForAllResponsesAndIgnoresDuplicateCallbacks() throws Exception {
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        worker.bindProviderMetrics(providerMetrics);
        var message = messageWithNetwork();
        message.body = "a".repeat(200);
        var submission = worker.submitCoordinated(message, (payload, policy) -> {
            throw new AssertionError("No retry expected");
        });
        assertThat(worker.coordinatedRequests).hasSize(2);
        assertThat(inFlight(worker)).isEqualTo(2);
        Object first = worker.coordinatedRequests.getFirst().getReferenceObject();
        Object last = worker.coordinatedRequests.getLast().getReferenceObject();
        worker.handleCoordinatedResponse(last, SmppConstants.STATUS_OK, "second");
        assertThat(submission.completion().toCompletableFuture()).isNotDone();
        worker.handleCoordinatedResponse(last, SmppConstants.STATUS_OK, "duplicate");
        assertThat(inFlight(worker)).isEqualTo(1);
        assertThat(responses(worker, "accepted")).isEqualTo(1);
        worker.handleCoordinatedResponse(first, SmppConstants.STATUS_OK, "first");
        submission.completion().toCompletableFuture().join();
        assertThat(worker.coordinatedHandoffs).isEqualTo(2);
        assertThat(worker.success).isEmpty();
        assertThat(worker.failures).isEmpty();
        assertThat(inFlight(worker)).isZero();
        assertThat(responses(worker, "accepted")).isEqualTo(2);
    }

    @Test
    void coordinatedRouterRetryPreservesFirstWholeMessageAndLaterPartPayloads() throws Exception {
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(Map.of(
                "status.retry.router", Integer.toString(SmppConstants.STATUS_INVDSTADR))), new Queue<>(), new CapturingTracker());
        var message = messageWithNetwork();
        message.body = "a".repeat(200);
        var retries = new java.util.ArrayList<StandardMessage>();
        var replacement = new CompletableFuture<Void>();
        var submission = worker.submitCoordinated(message, (payload, policy) -> {
            assertThat(policy).isEqualTo(SmppClientWorker.NackHandlePolicy.RETRY_ROUTER);
            retries.add(payload);
            return replacement;
        });
        worker.coordinatedRequests.forEach(request -> worker.handleCoordinatedResponse(
                request.getReferenceObject(), SmppConstants.STATUS_INVDSTADR, null));
        assertThat(retries).hasSize(2);
        assertThat(retries.getFirst()).isSameAs(message);
        assertThat(retries.getFirst().body).hasSize(200);
        assertThat(retries.getLast()).isNotSameAs(message);
        assertThat(retries.getLast().binheader).isNotBlank();
        assertThat(retries.getLast().body.length()).isLessThan(200);
        assertThat(submission.completion().toCompletableFuture()).isNotDone();
        assertThat(worker.failures).isEmpty();
        replacement.complete(null);
        submission.completion().toCompletableFuture().join();
    }

    @Test
    void recordsProviderCorrelationDirectlyOnSuccessfulResponse() throws Exception {
        var correlations = spy(new MemoryProviderCorrelationMap());
        var accepted = new Queue<StandardMessage>();
        var worker = correlationWorker("carrier-a", correlations, accepted);
        var message = messageWithDlrMetadata("account-a");
        var submission = submitWithoutRetry(worker, message);
        var beforeResponse = Instant.now();

        var reference = worker.coordinatedRequests.getFirst().getReferenceObject();
        worker.handleCoordinatedResponse(reference, SmppConstants.STATUS_OK, "provider-id");
        worker.handleCoordinatedResponse(reference, SmppConstants.STATUS_OK, "duplicate");
        submission.completion().toCompletableFuture().join();

        assertThat(correlations.find(new Key("carrier-a", "provider-id"))).hasValueSatisfying(correlation -> {
            assertThat(correlation.sourceId()).isEqualTo(message.serial);
            assertThat(correlation.returnMetadata()).isEqualTo(message.dlrReturnMetadata);
            assertThat(correlation.acceptedAt()).isBetween(beforeResponse, Instant.now());
        });
        verify(correlations).put(any(), any());
        assertThat(accepted.poll()).isNull();
    }

    @Test
    void keepsSameProviderMessageIdSeparateAcrossProviders() throws Exception {
        var accepted = new Queue<StandardMessage>();
        var correlations = new MemoryProviderCorrelationMap();
        var firstWorker = correlationWorker("carrier-a", correlations, accepted);
        var secondWorker = correlationWorker("carrier-b", correlations, accepted);
        var firstMessage = messageWithDlrMetadata("account-a");
        var secondMessage = messageWithDlrMetadata("account-b");
        var firstSubmission = submitWithoutRetry(firstWorker, firstMessage);
        var secondSubmission = submitWithoutRetry(secondWorker, secondMessage);

        respond(handler(firstWorker), firstWorker.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
        respond(handler(secondWorker), secondWorker.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
        firstSubmission.completion().toCompletableFuture().join();
        secondSubmission.completion().toCompletableFuture().join();

        assertThat(correlations.find(new Key("carrier-a", "provider-id"))).hasValueSatisfying(correlation -> {
            assertThat(correlation.sourceId()).isEqualTo(firstMessage.serial);
            assertThat(correlation.returnMetadata().accountId()).isEqualTo("account-a");
        });
        assertThat(correlations.find(new Key("carrier-b", "provider-id"))).hasValueSatisfying(correlation -> {
            assertThat(correlation.sourceId()).isEqualTo(secondMessage.serial);
            assertThat(correlation.returnMetadata().accountId()).isEqualTo("account-b");
        });
    }

    @Test
    void failedCorrelationWriteDoesNotRetryAcceptedSms() throws Exception {
        var accepted = new Queue<StandardMessage>();
        var correlations = mock(ProviderCorrelationMap.class);
        doThrow(new DlrStorageException("storage unavailable")).when(correlations).put(any(), any());
        var worker = correlationWorker("carrier-a", correlations, accepted);
        var submission = submitWithoutRetry(worker, messageWithDlrMetadata("account-a"));

        respond(handler(worker), worker.coordinatedRequests.getFirst(), SmppConstants.STATUS_OK);
        submission.completion().toCompletableFuture().join();

        verify(correlations).put(any(), any());
        assertThat(worker.coordinatedRequests).hasSize(1);
        assertThat(accepted.poll()).isNull();
        assertThat(metricRegistry.get("sendium.dlr.correlation.write.failures").counter().count()).isEqualTo(1);
    }

    @Test
    void finalProviderRejectionOffersAnEnrichedReceiptWithoutWritingACorrelation() throws Exception {
        var accepted = new Queue<StandardMessage>();
        var correlations = mock(ProviderCorrelationMap.class);
        var worker = correlationWorker("carrier-a", correlations, accepted);
        var message = messageWithDlrMetadata("account-a");

        worker.coordinatedProviderHandoff(message, SmppConstants.STATUS_INVDSTADR, null).toCompletableFuture().join();

        assertThat(accepted.poll()).isInstanceOfSatisfying(ClientDlr.class, receipt -> {
            assertThat(receipt.type).isEqualTo(StandardMessage.MSG_DLR);
            assertThat(receipt.serial).isEqualTo(message.serial);
            assertThat(receipt.state).isEqualTo(StandardMessage.DLR_STAT_FAILED);
            assertThat(receipt.extrid).isNull();
        });
        verifyNoInteractions(correlations);
    }

    @Test
    void moAcknowledgementRequiresAnAcceptedOffer() throws Exception {
        var accepted = new Queue<>(new java.util.concurrent.ArrayBlockingQueue<StandardMessage>(1));
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        worker.setAcceptedQueue(accepted);
        var deliver = new DeliverSm();
        deliver.setSourceAddress(new Address((byte) 1, (byte) 1, "1234"));
        deliver.setDestAddress(new Address((byte) 1, (byte) 1, "5678"));
        deliver.setShortMessage(CharsetUtil.encode("hello", CharsetUtil.NAME_GSM));

        assertThat(worker.parseMoAndCreateResponse(deliver).getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
        assertThat(worker.parseMoAndCreateResponse(deliver).getCommandStatus()).isEqualTo(SmppConstants.STATUS_SYSERR);
        assertThat(accepted.poll()).isInstanceOfSatisfying(ClientMo.class, mo -> {
            assertThat(mo.type).isEqualTo(StandardMessage.MSG_TEXT);
            assertThat(StandardMessage.getType(mo.type)).isEqualTo(StandardMessage.MSG_TYPE_TEXT);
            assertThat(mo.routingWorkKind()).isEqualTo("provider_mo");
            assertThat(mo.body).isEqualTo("hello");
            assertThat(mo.dcs).isEqualTo(deliver.getDataCoding());
        });
    }

    private TestSmppClientWorker correlationWorker(String provider, ProviderCorrelationMap correlations,
                                                   Queue<StandardMessage> accepted) {
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(Map.of("msg.hash.prefix", provider)),
                new Queue<>(), new CapturingTracker());
        worker.realCoordinatedHandoff = true;
        worker.setAcceptedQueue(accepted);
        worker.bindProviderCorrelations(correlations, metricRegistry);
        return worker;
    }

    private static StandardMessage messageWithDlrMetadata(String account) {
        var message = messageWithNetwork();
        message.serial = UUID.randomUUID().toString();
        message.body = "hello";
        message.dlrReturnMetadata = DlrReturnMetadata.smpp(account, "client", message.from, message.to);
        return message;
    }

    private static CoordinatedSmppSubmission<StandardMessage> submitWithoutRetry(TestSmppClientWorker worker,
                                                                                 StandardMessage message) throws Exception {
        return worker.submitCoordinated(message, (payload, policy) -> {
            throw new AssertionError("Provider acceptance must not retry the SMS");
        });
    }

    @Test
    void coordinatedTrackingFailureRetriesOnlyHandoffWithoutResubmittingProvider() throws Exception {
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        worker.bindProviderMetrics(providerMetrics);
        worker.failCoordinatedHandoff = true;
        var message = messageWithNetwork();
        message.body = "hello";
        var submission = worker.submitCoordinated(message, (payload, policy) -> {
            throw new AssertionError("No provider retry expected");
        });
        worker.handleCoordinatedResponse(worker.coordinatedRequests.getFirst().getReferenceObject(),
                SmppConstants.STATUS_OK, "accepted");
        assertThat(submission.handoffFailures()).hasSize(1);
        assertThat(submission.completion().toCompletableFuture()).isNotDone();
        worker.failCoordinatedHandoff = false;
        submission.retryPendingHandoffs();
        submission.completion().toCompletableFuture().join();
        assertThat(worker.coordinatedRequests).hasSize(1);
        assertThat(worker.coordinatedHandoffs).isEqualTo(2);
        assertThat(attempts(worker, "initial")).isEqualTo(1);
        assertThat(attempts(worker, "retry")).isZero();
        assertThat(inFlight(worker)).isZero();
        assertThat(responses(worker, "accepted")).isEqualTo(1);
    }

    @Test
    void defaultsSensitiveDiagnosticLoggingOff() {
        TestConfigurationProvider config = new TestConfigurationProvider();
        TestSmppClientWorker worker = new TestSmppClientWorker(config, new Queue<>(), new CapturingTracker());

        assertThat(worker.isPrintMsgs()).isFalse();
        assertThat(config.getBlnPrpt(worker._logPdus)).isFalse();
        assertThat(config.getBlnPrpt(worker._logBytes)).isFalse();
        assertThat(config.getBlnPrpt(worker._printResps)).isFalse();
        assertThat(config.getBlnPrpt(worker._printMos)).isFalse();
    }

    @Test
    void dlrProviderNameDefaultsToWorkerFullName() {
        TestSmppClientWorker worker = new TestSmppClientWorker(
                new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());

        assertThat(worker.getDlrProviderName()).isEqualTo("test");
    }

    @Test
    void dlrProviderNameUsesConfiguredSharedNamespace() {
        TestSmppClientWorker worker = new TestSmppClientWorker(
                new TestConfigurationProvider(Map.of("msg.hash.prefix", "provider-cluster")),
                new Queue<>(), new CapturingTracker());

        assertThat(worker.getDlrProviderName()).isEqualTo("provider-cluster");
    }

    @Test
    void blankDlrProviderNameFallsBackToWorkerFullName() {
        TestSmppClientWorker worker = new TestSmppClientWorker(
                new TestConfigurationProvider(Map.of("msg.hash.prefix", "   ")),
                new Queue<>(), new CapturingTracker());

        assertThat(worker.getDlrProviderName()).isEqualTo("test");
    }

    @Test
    void rawDlrAcknowledgementRequiresAnAcceptedOffer() throws Exception {
        var tracker = new CapturingTracker();
        var config = new TestConfigurationProvider(Map.of("registered.tlvs.dlr", "carrier_1400"));
        var worker = new TestSmppClientWorker(config, new Queue<>(), tracker);
        var accepted = new Queue<>(new java.util.concurrent.ArrayBlockingQueue<StandardMessage>(1));
        worker.setAcceptedQueue(accepted);
        var receipt = new DeliverSm();
        receipt.setSourceAddress(new Address((byte) 1, (byte) 1, "smsc"));
        receipt.setDestAddress(new Address((byte) 1, (byte) 1, "recipient"));
        receipt.setDataCoding(SmppConstants.DATA_CODING_DEFAULT);
        receipt.setShortMessage(CharsetUtil.encode(
                "id:abc123 sub:001 dlvrd:001 submit date:2401010000 done date:2401010001 stat:DELIVRD err:000 text:ok",
                CharsetUtil.NAME_GSM));
        receipt.addOptionalParameter(new Tlv((short) 1400, "network-a".getBytes()));

        assertThat(worker.parseDlrAndCreateResponse(receipt).getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
        assertThat(worker.parseDlrAndCreateResponse(receipt).getCommandStatus()).isEqualTo(SmppConstants.STATUS_SYSERR);
        assertThat(accepted.poll()).isInstanceOfSatisfying(gr.cytech.sendium.core.worker.RawProviderDlr.class, raw -> {
            assertThat(raw.providerKey().providerName()).isEqualTo(worker.getDlrProviderName());
            assertThat(raw.providerKey().providerMessageId()).isEqualTo("abc123");
            assertThat(raw.state).isEqualTo(StandardMessage.DLR_STAT_DELIVRD);
            assertThat(raw.tlvs).containsEntry("carrier_1400", "network-a");
        });
        assertThat(accepted.poll()).isNull();
        assertThat(tracker.dlrAttempts).isZero();
    }

    @Test
    void parseDlrAndCreateResponse_whenReceiptIsValid_enqueuesDlrWithRegisteredTlvs() throws Exception {
        TestConfigurationProvider config = new TestConfigurationProvider(Map.of(
                "registered.tlvs.dlr", "carrier_1400"));
        CapturingTracker tracker = new CapturingTracker();
        TestSmppClientWorker worker = new TestSmppClientWorker(config, new Queue<>(), tracker);

        DeliverSm deliverSm = new DeliverSm();
        deliverSm.setSourceAddress(new Address((byte) 1, (byte) 1, "smsc"));
        deliverSm.setDestAddress(new Address((byte) 1, (byte) 1, "recipient"));
        deliverSm.setDataCoding(SmppConstants.DATA_CODING_DEFAULT);
        deliverSm.setShortMessage(CharsetUtil.encode(
                "id:abc123 sub:001 dlvrd:001 submit date:2401010000 done date:2401010001 stat:DELIVRD err:000 text:ok",
                CharsetUtil.NAME_GSM));
        deliverSm.addOptionalParameter(new Tlv((short) 1400, "network-a".getBytes()));

        PduResponse response = worker.parseDlrAndCreateResponse(deliverSm);

        assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
        assertThat(tracker.dlrProviderMessageId).isEqualTo("abc123");
        assertThat(tracker.dlrFrom).isEqualTo("smsc");
        assertThat(tracker.dlrTo).isEqualTo("recipient");
        assertThat(tracker.dlrState).isEqualTo(StandardMessage.DLR_STAT_DELIVRD);
        assertThat(tracker.dlrTlvs).containsEntry("carrier_1400", "network-a");
    }

    @Test
    void parseDlrAndCreateResponse_whenReceiptIsIntermediate_acknowledgesWithoutEnqueuing() throws Exception {
        CapturingTracker tracker = new CapturingTracker();
        TestSmppClientWorker worker = new TestSmppClientWorker(
                new TestConfigurationProvider(), new Queue<>(), tracker);

        for (String state : Set.of("ACCEPTD", "ENROUTE")) {
            DeliverSm deliverSm = new DeliverSm();
            deliverSm.setSourceAddress(new Address((byte) 1, (byte) 1, "smsc"));
            deliverSm.setDestAddress(new Address((byte) 1, (byte) 1, "recipient"));
            deliverSm.setDataCoding(SmppConstants.DATA_CODING_DEFAULT);
            deliverSm.setShortMessage(CharsetUtil.encode(
                    "id:abc123 sub:001 dlvrd:000 submit date:2401010000 done date: stat:" + state +
                            " err:000 text:pending",
                    CharsetUtil.NAME_GSM));

            PduResponse response = worker.parseDlrAndCreateResponse(deliverSm);

            assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
        }
        assertThat(tracker.dlrAttempts).isZero();
    }

    @Test
    void parseDlrAndCreateResponse_whenStorageFails_returnsSystemErrorForProviderRetry() throws Exception {
        CapturingTracker tracker = new CapturingTracker();
        tracker.failDlrCreation = true;
        TestSmppClientWorker worker = new TestSmppClientWorker(
                new TestConfigurationProvider(), new Queue<>(), tracker);
        DeliverSm deliverSm = new DeliverSm();
        deliverSm.setSourceAddress(new Address((byte) 1, (byte) 1, "smsc"));
        deliverSm.setDestAddress(new Address((byte) 1, (byte) 1, "recipient"));
        deliverSm.setDataCoding(SmppConstants.DATA_CODING_DEFAULT);
        deliverSm.setShortMessage(CharsetUtil.encode(
                "id:abc123 sub:001 dlvrd:001 submit date:2401010000 done date:2401010001 stat:DELIVRD err:000 text:ok",
                CharsetUtil.NAME_GSM));

        PduResponse response = worker.parseDlrAndCreateResponse(deliverSm);

        assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_SYSERR);
        assertThat(tracker.dlrAttempts).isEqualTo(1);
    }

    @Test
    void asynchronousParserWaitsForPersistenceAndMapsRollbackToRetryableError() throws Exception {
        var commit = new CompletableFuture<Void>();
        CapturingTracker tracker = new CapturingTracker() {
            @Override
            public CompletionStage<Void> createAndEnqueueDlrAsync(int mqid, String providerMessageId,
                    String hash, String from, String to, String body, int state, String errorCode,
                    HashMap<String, String> tlvs) {
                return commit;
            }
        };
        var worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), tracker);
        DeliverSm receipt = new DeliverSm();
        receipt.setSourceAddress(new Address((byte) 1, (byte) 1, "smsc"));
        receipt.setDestAddress(new Address((byte) 1, (byte) 1, "recipient"));
        receipt.setDataCoding(SmppConstants.DATA_CODING_DEFAULT);
        receipt.setShortMessage(CharsetUtil.encode(
                "id:abc123 sub:001 dlvrd:001 submit date:2401010000 done date:2401010001 stat:DELIVRD err:000 text:ok",
                CharsetUtil.NAME_GSM));

        var response = worker.parseDlrAndCreateResponseAsync(receipt).toCompletableFuture();
        assertThat(response).isNotDone();
        commit.completeExceptionally(new DlrStorageException("batch rolled back"));
        assertThat(response.join().getCommandStatus()).isEqualTo(SmppConstants.STATUS_SYSERR);
    }

    @Test
    void parseDlrAndCreateResponse_whenReceiptHasNoMessageId_returnsSystemError() throws Exception {
        TestSmppClientWorker worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        DeliverSm deliverSm = new DeliverSm();
        deliverSm.setSourceAddress(new Address((byte) 1, (byte) 1, "smsc"));
        deliverSm.setDestAddress(new Address((byte) 1, (byte) 1, "recipient"));
        deliverSm.setDataCoding(SmppConstants.DATA_CODING_DEFAULT);
        deliverSm.setShortMessage(CharsetUtil.encode(
                "id: sub:001 dlvrd:000 submit date:2401010000 done date:2401010001 stat:UNDELIV err:001 text:failed",
                CharsetUtil.NAME_GSM));

        PduResponse response = worker.parseDlrAndCreateResponse(deliverSm);

        assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_SYSERR);
    }

    @Test
    void parseMoAndCreateResponse_whenForwardUrlConfigured_forwardsDecodedMo() throws Exception {
        TestConfigurationProvider config = new TestConfigurationProvider(Map.of(
                "forward.mo.url", "http://example.test/mo",
                "forward.mo.format", "JSON"));
        CapturingForwardMoService forwardMoService = new CapturingForwardMoService();
        TestSmppClientWorker worker = new TestSmppClientWorker(config, new Queue<>(), new CapturingTracker(),
                new TestWorkerResourceProvider(forwardMoService));
        DeliverSm deliverSm = new DeliverSm();
        deliverSm.setSourceAddress(new Address((byte) 1, (byte) 1, "sender"));
        deliverSm.setDestAddress(new Address((byte) 1, (byte) 1, "shortcode"));
        deliverSm.setDataCoding(SmppConstants.DATA_CODING_DEFAULT);
        deliverSm.setShortMessage(CharsetUtil.encode("hello\0", CharsetUtil.NAME_GSM));

        PduResponse response = worker.parseMoAndCreateResponse(deliverSm);

        assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
        assertThat(forwardMoService.forwardUrl).isEqualTo("http://example.test/mo");
        assertThat(forwardMoService.format).isEqualTo(ForwardMoService.ForwardFormat.JSON);
        assertThat(forwardMoService.context.from()).isEqualTo("sender");
        assertThat(forwardMoService.context.to()).isEqualTo("shortcode");
        assertThat(forwardMoService.context.text()).isEqualTo("hello");
        assertThat(forwardMoService.context.ingateway()).isEmpty();
        assertThat(forwardMoService.context.messageCenter()).isEmpty();
        assertThat(forwardMoService.context.dataCoding()).isEqualTo(SmppConstants.DATA_CODING_DEFAULT);
    }

    @Test
    void parseMoAndCreateResponse_whenPayloadTlvAndUdhi_forwardsBodyWithoutHeader() throws Exception {
        TestConfigurationProvider config = new TestConfigurationProvider(Map.of(
                "forward.mo.url", "http://example.test/mo"));
        CapturingForwardMoService forwardMoService = new CapturingForwardMoService();
        TestSmppClientWorker worker = new TestSmppClientWorker(config, new Queue<>(), new CapturingTracker(),
                new TestWorkerResourceProvider(forwardMoService));
        SubmitSm submitSm = new SubmitSm();
        submitSm.setSourceAddress(new Address((byte) 1, (byte) 1, "sender"));
        submitSm.setDestAddress(new Address((byte) 1, (byte) 1, "shortcode"));
        submitSm.setDataCoding(SmppConstants.DATA_CODING_DEFAULT);
        submitSm.setEsmClass(SmppConstants.ESM_CLASS_UDHI_MASK);
        submitSm.addOptionalParameter(new Tlv(
                SmppConstants.TAG_MESSAGE_PAYLOAD,
                new byte[]{0x05, 0x00, 0x03, 0x01, 0x02, 0x01, 'H', 'i'}));

        PduResponse response = worker.parseMoAndCreateResponse(submitSm);

        assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
        assertThat(forwardMoService.context.text()).isEqualTo("Hi");
        assertThat(forwardMoService.context.from()).isEqualTo("sender");
        assertThat(forwardMoService.context.to()).isEqualTo("shortcode");
    }

    @Test
    void handleResponse_whenStatusOk_marksSuccess() {
        TestSmppClientWorker worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        StandardMessage msg = messageWithNetwork();

        worker.handleResponse(handler(worker), SmppConstants.STATUS_OK, "smsc-1", msg);

        assertThat(worker.success).containsExactly(msg);
        assertThat(worker.temporaryFailures).isEmpty();
        assertThat(worker.failures).isEmpty();
    }

    @Test
    void handleResponse_whenRetryWorkerStatus_marksTemporaryFailure() {
        TestSmppClientWorker worker = new TestSmppClientWorker(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        StandardMessage msg = messageWithNetwork();

        worker.handleResponse(handler(worker), SmppConstants.STATUS_THROTTLED, null, msg);

        assertThat(worker.temporaryFailures).containsExactly(msg);
    }

    @Test
    void handleResponse_whenRetryRouterStatus_removesHlrAndFailsToRouter() {
        TestConfigurationProvider config = new TestConfigurationProvider(Map.of(
                "status.retry.router", Integer.toString(SmppConstants.STATUS_INVDSTADR)));
        TestSmppClientWorker worker = new TestSmppClientWorker(config, new Queue<>(), new CapturingTracker());
        StandardMessage msg = messageWithNetwork();

        worker.handleResponse(handler(worker), SmppConstants.STATUS_INVDSTADR, null, msg);

        assertThat(worker.failures).containsExactly(msg);
        assertThat(msg.cnetwork).isZero();
        assertThat(msg.outgateway).isEmpty();
    }

    @Test
    void handleResponse_whenFailStatus_recordsFailureDlr() {
        TestConfigurationProvider config = new TestConfigurationProvider(Map.of(
                "status.fail", Integer.toString(SmppConstants.STATUS_INVMSGLEN),
                "resp.errcodes", SmppConstants.STATUS_INVMSGLEN + "_7"));
        CapturingTracker tracker = new CapturingTracker();
        TestSmppClientWorker worker = new TestSmppClientWorker(config, new Queue<>(), tracker);
        StandardMessage msg = messageWithNetwork();

        worker.handleResponse(handler(worker), SmppConstants.STATUS_INVMSGLEN, "smsc-2", msg);

        assertThat(tracker.dlrMqId).isEqualTo(17);
        assertThat(tracker.dlrProviderMessageId).isEqualTo("smsc-2");
        assertThat(tracker.dlrState).isEqualTo(StandardMessage.DLR_STAT_FAILED);
        assertThat(tracker.dlrErrorCode).isEqualTo("7");
    }

    @Test
    void updateSendStatusAndProviderMessageId_whenStorageFails_keepsSubmitResponseCallbackAlive() {
        CapturingTracker tracker = new CapturingTracker();
        tracker.failProviderLink = true;
        TestSmppClientWorker worker = new TestSmppClientWorker(
                new TestConfigurationProvider(), new Queue<>(), tracker);
        StandardMessage msg = messageWithNetwork();
        msg.serial = "gateway-17";

        String providerMessageId = worker.updateSendStatusAndProviderMessageId("smsc-17", msg);

        assertThat(providerMessageId).isEqualTo("smsc-17");
        assertThat(tracker.linkAttempts).isEqualTo(1);
    }

    @Test
    void updateSendStatusAndProviderMessageId_whenResponseIdIsBlank_skipsTracking() {
        CapturingTracker tracker = new CapturingTracker();
        TestSmppClientWorker worker = new TestSmppClientWorker(
                new TestConfigurationProvider(), new Queue<>(), tracker);
        StandardMessage msg = messageWithNetwork();
        msg.serial = "gateway-17";

        String providerMessageId = worker.updateSendStatusAndProviderMessageId("   ", msg);

        assertThat(providerMessageId).isNull();
        assertThat(tracker.linkAttempts).isZero();
    }

    @Test
    void failMessage_whenStorageFails_attemptsDlrWithoutEscapingCallback() {
        CapturingTracker tracker = new CapturingTracker();
        tracker.failDlrCreation = true;
        TestSmppClientWorker worker = new TestSmppClientWorker(
                new TestConfigurationProvider(), new Queue<>(), tracker);
        StandardMessage msg = messageWithNetwork();
        msg.serial = "gateway-17";

        worker.failMessage(SmppConstants.STATUS_INVMSGLEN, "smsc-17", msg);

        assertThat(tracker.linkAttempts).isZero();
        assertThat(tracker.dlrAttempts).isEqualTo(1);
    }

    private static SmppClientSessionHandler handler(TestSmppClientWorker worker) {
        return new SmppClientSessionHandler(worker, new SmppClientWorker.ConnectionInfo(
                null, "localhost", 2775, SmppClientWorker.ConnectionType.NORMAL));
    }

    private static StandardMessage messageWithNetwork() {
        StandardMessage msg = new StandardMessage();
        msg.msgId = 17;
        msg.from = "from";
        msg.to = "to";
        msg.cnetwork = 20201;
        msg.outgateway = "hlr-route";
        return msg;
    }

    @Vetoed
    private static final class LegacyRateWorker extends TestSmppClientWorker {
        private int permits;
        private int legacySends;
        private int coordinatedSends;
        private Runnable afterPermit = () -> { };

        private LegacyRateWorker() {
            super(new TestConfigurationProvider(), new Queue<>(), new CapturingTracker());
        }

        private void useQueue(Queue<StandardMessage> queue) {
            var resources = mock(WorkerResourceProvider.class);
            var queues = mock(QueueProvider.class);
            when(resources.geQueueProvider()).thenReturn(queues);
            when(queues.subscribe(getFullName(), getQueueName(), false)).thenReturn(queue);
            workerResources = resources;
            checkSubscribeMessageQueue();
        }

        private void configureRate(double rate) {
            configurationProvider.setProperty("tps", Double.toString(rate));
            configRateLimiter();
        }

        @Override
        protected void applyRateLimit() {
            permits++;
            super.applyRateLimit();
            afterPermit.run();
        }

        @Override
        public StandardMessage doMessage(int threadIndex, StandardMessage message) {
            legacySends++;
            keepOnRunning = false;
            return null;
        }

        @Override
        protected void sendCoordinatedRequest(SubmitSm request) {
            coordinatedSends++;
        }
    }

    @Vetoed
    private static final class LifecycleRouting extends StandardRoutingManager {
        private final java.util.List<AbstractOutWorker> providers;

        private LifecycleRouting(java.util.List<AbstractOutWorker> providers) {
            this.providers = providers;
        }

        private void use(String rule) {
            parseNewRoutingTable(RoutingFileParser.parseRoutingTable(java.util.List.of(rule)), providers);
        }
    }

    private static class TestSmppClientWorker extends SmppClientWorker<StandardMessage> {
        private volatile boolean testPaused;
        private volatile int preparations;
        private volatile int rateChecks;
        private CompletableFuture<Void> rateGate;
        private CountDownLatch rateEntered = new CountDownLatch(1);
        private final Set<Thread> rateThreads = java.util.concurrent.ConcurrentHashMap.newKeySet();
        private boolean mapCharacters;
        private gr.cytech.sendium.external.filter.FilterStatusCodes preparationStatus;
        private final CountDownLatch pauseChecked = new CountDownLatch(1);

        @Override
        public boolean isPause() {
            pauseChecked.countDown();
            return testPaused || super.isPause();
        }

        @Override
        protected void applyRateLimit() {
            synchronized (this) {
                rateChecks++;
            }
            rateThreads.add(Thread.currentThread());
            if (rateGate != null) {
                rateEntered.countDown();
                rateGate.join();
            }
            super.applyRateLimit();
        }

        @Override
        protected void checkBeforeDoMessageFilters(StandardMessage message) throws java.io.IOException {
            preparations++;
            if (preparationStatus != null) {
                var status = preparationStatus;
                preparationStatus = null;
                throw new gr.cytech.sendium.external.filter.FilterException(null, status, message, "test filter");
            }
            super.checkBeforeDoMessageFilters(message);
        }
        private final java.util.concurrent.Semaphore requestsSeen = new java.util.concurrent.Semaphore(0);

        private void awaitRequests(int count) throws InterruptedException {
            while (coordinatedRequests.size() < count) {
                assertThat(requestsSeen.tryAcquire(5, TimeUnit.SECONDS)).isTrue();
            }
        }

        @Override
        protected String charMap(String body) {
            return mapCharacters ? body.replace('a', 'b') : body;
        }

        @Override
        public boolean verifyConnectivity() {
            return true;
        }
        private final java.util.List<SubmitSm> coordinatedRequests = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final CountDownLatch requestsReady = new CountDownLatch(1);
        private volatile int expectedRequests = Integer.MAX_VALUE;
        private int coordinatedHandoffs;
        private boolean failCoordinatedHandoff;
        private boolean realCoordinatedHandoff;
        private int failSendNumber;

        @Override
        protected void sendCoordinatedRequest(SubmitSm request) throws java.io.IOException {
            coordinatedRequests.add(request);
            requestsSeen.release();
            if (coordinatedRequests.size() == failSendNumber) {
                throw new java.io.IOException("submit unavailable");
            }
            if (coordinatedRequests.size() >= expectedRequests) {
                requestsReady.countDown();
            }
        }

        @Override
        protected CompletionStage<Void> coordinatedProviderHandoff(StandardMessage message, int status, String providerId) {
            if (realCoordinatedHandoff) {
                return super.coordinatedProviderHandoff(message, status, providerId);
            }
            coordinatedHandoffs++;
            return failCoordinatedHandoff ? CompletableFuture.failedStage(new DlrStorageException("unavailable")) :
                    CompletableFuture.completedStage(null);
        }
        private final java.util.List<StandardMessage> success = new java.util.ArrayList<>();
        private final java.util.List<StandardMessage> temporaryFailures = new java.util.ArrayList<>();
        private final java.util.List<StandardMessage> failures = new java.util.ArrayList<>();

        TestSmppClientWorker(SendiumConfigurationProvider configurationProvider,
                             Queue<StandardMessage> routerQueue,
                             Tracker<StandardMessage> tracker) {
            super(configurationProvider, routerQueue, new ScheduledThreadPoolExecutor(1));
            this.messageTracker = tracker;
            this.suspendAuto = false;
        }

        TestSmppClientWorker(SendiumConfigurationProvider configurationProvider,
                             Queue<StandardMessage> routerQueue,
                             Tracker<StandardMessage> tracker,
                             WorkerResourceProvider workerResourceProvider) {
            this(configurationProvider, routerQueue, tracker);
            this.workerResources = workerResourceProvider;
        }

        @Override
        protected void successMessage(String respMessageId, StandardMessage msg) {
            success.add(msg);
        }

        @Override
        public void onMessageTemporaryFailed(StandardMessage m) {
            temporaryFailures.add(m);
        }

        @Override
        public void onMessageFailed(StandardMessage m) {
            failures.add(m);
        }
    }

    private static class TestWorkerResourceProvider extends WorkerResourceProvider {
        private final ForwardMoService forwardMoService;

        private TestWorkerResourceProvider(ForwardMoService forwardMoService) {
            this.forwardMoService = forwardMoService;
        }

        @Override
        public ForwardMoService getForwardMoService() {
            return forwardMoService;
        }
    }

    private static class CapturingForwardMoService extends ForwardMoService {
        private String forwardUrl;
        private MoContext context;
        private ForwardFormat format;

        @Override
        public void forwardMo(String forwardUrl, MoContext ctx, ForwardFormat format) {
            this.forwardUrl = forwardUrl;
            this.context = ctx;
            this.format = format;
        }
    }

    private static class CapturingTracker implements Tracker<StandardMessage> {
        private int dlrMqId;
        private String dlrProviderMessageId;
        private String dlrFrom;
        private String dlrTo;
        private int dlrState;
        private String dlrErrorCode;
        private HashMap<String, String> dlrTlvs;
        private boolean failProviderLink;
        private boolean failDlrCreation;
        private int linkAttempts;
        private int dlrAttempts;

        @Override
        public void init() {
        }

        @Override
        public boolean stop() {
            return true;
        }

        @Override
        public void configure(String key, String newValue, String oldValue) {
        }

        @Override
        public int updateSendStatusAndExtID(String hashedProviderMessageId, StandardMessage message,
                                            String providerMessageId) {
            linkAttempts++;
            if (failProviderLink) {
                throw new DlrStorageException("Failed to link provider DLR ID");
            }
            return 1;
        }

        @Override
        public String getHashedMessageID(String messageId) {
            return "hashed-" + messageId;
        }

        @Override
        public String getVendorPriceGateway() {
            return "";
        }

        @Override
        public void createAndEnqueueDLR(int mqid, String providerMessageId, String hashedProviderMessageId,
                                        String from, String to, String body, int state, String errorCode,
                                        HashMap<String, String> tlvs) {
            dlrAttempts++;
            if (failDlrCreation) {
                throw new DlrStorageException("Failed to resolve DLR state");
            }
            this.dlrMqId = mqid;
            this.dlrProviderMessageId = providerMessageId;
            this.dlrFrom = from;
            this.dlrTo = to;
            this.dlrState = state;
            this.dlrErrorCode = errorCode;
            this.dlrTlvs = tlvs;
        }

        @Override
        public void createAndEnqueueSubmissionFailure(StandardMessage message, String providerMessageId,
                                                       String hashedProviderMessageId, String body,
                                                       int state, String errorCode,
                                                       HashMap<String, String> tlvs) {
            dlrAttempts++;
            if (failDlrCreation) {
                throw new DlrStorageException("Failed to persist submission failure DLR");
            }
            this.dlrMqId = message.msgId;
            this.dlrProviderMessageId = providerMessageId;
            this.dlrFrom = message.from;
            this.dlrTo = message.to;
            this.dlrState = state;
            this.dlrErrorCode = errorCode;
            this.dlrTlvs = tlvs;
        }

        @Override
        public int getConfiguredMccMnc() {
            return 0;
        }
    }

    private static class TestConfigurationProvider implements SendiumConfigurationProvider {
        private final Map<String, String> props = new HashMap<>();

        TestConfigurationProvider() {
            this(Map.of());
        }

        TestConfigurationProvider(Map<String, String> overrides) {
            props.putAll(overrides);
        }

        @Override
        public long getLongPrpt(String[] props) {
            return Long.parseLong(getPrpt(props));
        }

        @Override
        public long getLongPrpt(String prop, long def) {
            return Long.parseLong(this.props.getOrDefault(prop, Long.toString(def)));
        }

        @Override
        public String getPrpt(String[] props) {
            return this.props.getOrDefault(props[0], props[1]);
        }

        @Override
        public String getPrpt(String prop) {
            return props.get(prop);
        }

        @Override
        public String getPrpt(String property, String defaultValue) {
            return props.getOrDefault(property, defaultValue);
        }

        @Override
        public int getIntPrpt(String[] props) {
            return Integer.parseInt(getPrpt(props));
        }

        @Override
        public int getIntPrpt(String s, int intPrpt) {
            return Integer.parseInt(props.getOrDefault(s, Integer.toString(intPrpt)));
        }

        @Override
        public boolean getBlnPrpt(String[] props) {
            return Boolean.parseBoolean(getPrpt(props));
        }

        @Override
        public boolean getBlnPrpt(String s, boolean defaultValue) {
            return Boolean.parseBoolean(props.getOrDefault(s, Boolean.toString(defaultValue)));
        }

        @Override
        public void loadDefaultParams(String[][] prms) {
            for (String[] prm : prms) {
                props.putIfAbsent(prm[0], prm[1]);
            }
        }

        @Override
        public void loadDefaultParams(String prefix, String[][] prms) {
            for (String[] prm : prms) {
                props.putIfAbsent(prefix + "." + prm[0], prm[1]);
            }
        }

        @Override
        public boolean storeProperties(Map<String, String> props) {
            this.props.putAll(props);
            return true;
        }

        @Override
        public void addPropertyChangeListener(PropertyChangeListener propertyChanged) {
        }

        @Override
        public void removePropertyChangeListener(PropertyChangeListener propertyChangeListener) {
        }

        @Override
        public Set<String> getAllKeysReadOnly() {
            return Set.copyOf(props.keySet());
        }

        @Override
        public String setProperty(String s, String aFalse) {
            return props.put(s, aFalse);
        }
    }
}
