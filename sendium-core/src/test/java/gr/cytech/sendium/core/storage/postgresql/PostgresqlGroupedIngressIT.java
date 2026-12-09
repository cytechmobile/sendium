package gr.cytech.sendium.core.storage.postgresql;

import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.pdu.Pdu;
import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.pdu.SubmitSmResp;
import gr.cytech.sendium.conf.SendiumConfigurationProvider;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundDlrPolicy;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.PendingMessageStore;
import gr.cytech.sendium.core.storage.RoutedWorkStore;
import gr.cytech.sendium.core.storage.SelectedRouterStore;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import gr.cytech.sendium.core.smpp.server.InEvent;
import gr.cytech.sendium.core.smpp.server.SmppServerWorker;
import gr.cytech.sendium.core.storage.memory.MemoryRoutedWorkStore;
import gr.cytech.sendium.core.storage.memory.MemorySelectedRouterStore;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlAdmissionBatch.Outcome;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlAdmissionBatch.Request;
import gr.cytech.sendium.core.worker.MemoryDlrReservations;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLTransientConnectionException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.CAPACITY_EXCEEDED;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(30)
class PostgresqlGroupedIngressIT extends PostgresqlStorageITSupport {
    @Test
    void concurrentAdmissionsShareCommit() throws Exception {
        var counter = configure(new JdbcOperationCounter());
        try (var pending = new PostgresqlPendingMessageStore(counter, 100);
             var coordinator = coordinator(pending, OutboundDlrPolicy.UNRESTRICTED);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            coordinator.start();
            var ready = new CountDownLatch(10);
            var proceed = new CountDownLatch(1);
            var results = new ArrayList<Future<SourceId>>();
            var before = counter.snapshot();
            try {
                for (int index = 0; index < 10; index++) {
                    var source = source();
                    results.add(callers.submit(() -> {
                        ready.countDown();
                        assertThat(proceed.await(5, TimeUnit.SECONDS)).isTrue();
                        return coordinator.accept(source, message(source, "grouped"));
                    }));
                }
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                proceed.countDown();
                for (var result : results) {
                    assertThat(result.get(5, TimeUnit.SECONDS)).isNotNull();
                }
                var costs = counter.snapshot().since(before);
                assertThat(count("message_source")).isEqualTo(10);
                assertThat(costs.commits()).as("overlapping admissions must share commits").isLessThan(10);
                assertThat(costs.connections()).isZero();
            } finally {
                proceed.countDown();
            }
        }
    }

    @Test
    void collectionDeadlineFlushesPartialBatch() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4);
             var coordinator = coordinator(pending, OutboundDlrPolicy.UNRESTRICTED);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            coordinator.start();
            var clock = installManualCollector(coordinator, pending);
            try {
                var source = source();
                var original = message(source, "immutable");
                var first = callers.submit(() -> coordinator.accept(source, original));
                awaitQueued(coordinator, 1);
                original.body = "caller-mutated";
                clock.advance(50);
                var other = source();
                var second = callers.submit(() -> coordinator.accept(other, message(other, "second")));
                awaitQueued(coordinator, 2);
                clock.advance(49);
                assertThat(first.isDone()).isFalse();
                assertThat(second.isDone()).isFalse();
                assertThat(count("message_source")).isZero();
                clock.advance(1);
                assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(source);
                assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(other);
                assertThat(pending.find(source).orElseThrow().body).isEqualTo("immutable");
            } finally {
                coordinator.beginShutdown();
            }
        }
    }

    @Test
    void fullBatchFlushesBeforeCollectionDeadline() throws Exception {
        var counter = configure(new JdbcOperationCounter());
        try (var pending = new PostgresqlPendingMessageStore(counter, 100);
             var coordinator = coordinator(pending, OutboundDlrPolicy.UNRESTRICTED);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            coordinator.start();
            var clock = installManualCollector(coordinator, pending);
            try {
                var results = new ArrayList<Future<SourceId>>();
                var before = counter.snapshot();
                for (int index = 0; index < 100; index++) {
                    var source = source();
                    results.add(callers.submit(() -> coordinator.accept(source, message(source, "full-batch"))));
                }
                awaitQueued(coordinator, 100);
                clock.advance(0);
                for (var result : results) {
                    assertThat(result.get(5, TimeUnit.SECONDS)).isNotNull();
                }
                var costs = counter.snapshot().since(before);
                assertThat(costs.commits()).isOne();
                assertThat(costs.sqlCalls()).isEqualTo(5);
                var evidence = Path.of("target", "postgresql-qualification", "operation-cost", "coordinator-admission-100.tsv");
                Files.createDirectories(evidence.getParent());
                Files.writeString(evidence, "sources\tsqlCalls\tqueries\tbatches\tbatchEntries\tcommits\tscheduler\n" +
                        "100\t" + costs.sqlCalls() + "\t" + costs.queries() + "\t" + costs.batches() + "\t" +
                        costs.batchEntries() + "\t" + costs.commits() + "\tcontrolled-collection-clock\n");
            } finally {
                coordinator.beginShutdown();
            }
        }
    }

    @Test
    void invalidMemberDoesNotConsumePeersDlrReservation() throws Exception {
        var ledger = new MemoryDlrReservations(1);
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var coordinator = coordinator(pending, ledger);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            coordinator.start();
            var clock = installManualCollector(coordinator, pending);
            try {
                var invalidSource = source();
                var invalid = message(invalidSource, "invalid");
                invalid.priority = 0;
                invalid.dlrReturnMetadata = DlrReturnMetadata.smpp("account", "system", "sender", "recipient");
                var rejected = callers.submit(() -> coordinator.accept(invalidSource, invalid));
                awaitQueued(coordinator, 1);
                var validSource = source();
                var valid = message(validSource, "valid");
                valid.dlrReturnMetadata = invalid.dlrReturnMetadata;
                var accepted = callers.submit(() -> coordinator.accept(validSource, valid));
                awaitQueued(coordinator, 2);
                clock.advance(100);
                assertThatThrownBy(() -> rejected.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(OutboundStorageException.class);
                assertThat(accepted.get(5, TimeUnit.SECONDS)).isEqualTo(validSource);
                assertThat(ledger.usedCapacity()).isOne();
                assertThat(count("message_source")).isOne();
            } finally {
                coordinator.beginShutdown();
            }
        }
    }

    @Test
    void policyRejectedMemberDoesNotClaimItsSourceFromValidPeer() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var coordinator = coordinator(pending, OutboundDlrPolicy.DISABLED);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            coordinator.start();
            var clock = installManualCollector(coordinator, pending);
            try {
                var source = source();
                var dlr = message(source, "rejected");
                dlr.dlrReturnMetadata = DlrReturnMetadata.smpp("account", "system", "sender", "recipient");
                var rejected = callers.submit(() -> coordinator.accept(source, dlr));
                awaitQueued(coordinator, 1);
                var accepted = callers.submit(() -> coordinator.accept(source, message(source, "accepted")));
                awaitQueued(coordinator, 2);
                clock.advance(100);
                assertThatThrownBy(() -> rejected.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(OutboundStorageException.class)
                        .satisfies(failure -> assertThat(((OutboundStorageException) failure.getCause()).reason())
                                .isEqualTo(OutboundStorageException.Reason.UNSUPPORTED));
                assertThat(accepted.get(5, TimeUnit.SECONDS)).isEqualTo(source);
                assertThat(pending.find(source).orElseThrow().body).isEqualTo("accepted");
                assertThat(count("message_source")).isOne();
            } finally {
                coordinator.beginShutdown();
            }
        }
    }

    @Test
    void duplicateWithinGroupReusesReservationAndOriginalSnapshot() throws Exception {
        var ledger = new MemoryDlrReservations(1);
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var coordinator = coordinator(pending, ledger);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            coordinator.start();
            var clock = installManualCollector(coordinator, pending);
            try {
                var source = source();
                var original = message(source, "original");
                original.dlrReturnMetadata = DlrReturnMetadata.smpp("account", "system", "sender", "recipient");
                var first = callers.submit(() -> coordinator.accept(source, original));
                awaitQueued(coordinator, 1);
                var replay = message(source, "ignored");
                replay.priority = 0;
                replay.dlrReturnMetadata = original.dlrReturnMetadata;
                var duplicate = callers.submit(() -> coordinator.accept(source, replay));
                awaitQueued(coordinator, 2);
                clock.advance(100);
                assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(source);
                assertThat(duplicate.get(5, TimeUnit.SECONDS)).isEqualTo(source);
                assertThat(ledger.usedCapacity()).isOne();
                assertThat(pending.find(source).orElseThrow().body).isEqualTo("original");
                assertThat(count("message_source")).isOne();
            } finally {
                coordinator.beginShutdown();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = FaultDataSource.Failure.class, names = {"BEFORE_COMMIT", "AFTER_COMMIT"})
    void failedCommitFailsEveryWaitingCallerAndPreservesUncertainReservations(FaultDataSource.Failure failure) throws Exception {
        var faults = configure(new FaultDataSource());
        var ledger = new MemoryDlrReservations(2);
        try (var pending = new PostgresqlPendingMessageStore(faults, 2);
             var coordinator = coordinator(pending, ledger);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            coordinator.start();
            var clock = installManualCollector(coordinator, pending);
            try {
                var requests = new ArrayList<Future<SourceId>>();
                for (int index = 0; index < 2; index++) {
                    var source = source();
                    var message = message(source, "uncertain");
                    message.dlrReturnMetadata = DlrReturnMetadata.smpp("account", "system", "sender", "recipient");
                    requests.add(callers.submit(() -> coordinator.accept(source, message)));
                    awaitQueued(coordinator, index + 1);
                }
                faults.next.set(failure);
                clock.advance(100);
                for (var request : requests) {
                    assertUnavailable(request);
                }
                assertThat(ledger.usedCapacity()).isEqualTo(2);
                assertThat(count("message_source")).isEqualTo(failure == FaultDataSource.Failure.AFTER_COMMIT ? 2 : 0);
                assertThat(coordinator.isReady()).isFalse();
                assertReason(() -> coordinator.accept(source(), message(source(), "failed-owner")), UNAVAILABLE);
            } finally {
                coordinator.beginShutdown();
            }
        }
    }

    @Test
    void queueCapacityRejectsWithoutLeakingReservations() throws Exception {
        var reservations = new AtomicInteger();
        OutboundDlrPolicy policy = (source, message) -> {
            reservations.incrementAndGet();
            return reservations::decrementAndGet;
        };
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2000);
             var coordinator = coordinator(pending, policy);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            coordinator.start();
            installManualCollector(coordinator, pending);
            var results = new ArrayList<Future<SourceId>>();
            try {
                for (int index = 0; index < 1000; index++) {
                    var source = source();
                    results.add(callers.submit(() -> coordinator.accept(source, message(source, "queued"))));
                }
                awaitQueued(coordinator, 1000);
                var overflow = source();
                assertReason(() -> coordinator.accept(overflow, message(overflow, "overflow")), CAPACITY_EXCEEDED);
                assertThat(reservations.get()).isZero();
                assertThat(count("message_source")).isZero();
            } finally {
                coordinator.beginShutdown();
            }
            for (var result : results) {
                assertUnavailable(result);
            }
            assertThat(reservations.get()).isZero();
        }
    }

    @Test
    void shutdownCompletesWaitingCallers() throws Exception {
        var gate = new CommitGateSource();
        try (var pending = new PostgresqlPendingMessageStore(gate, 100);
             var coordinator = coordinator(pending, OutboundDlrPolicy.UNRESTRICTED);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            coordinator.start();
            gate.block.set(true);
            var source = source();
            var writing = callers.submit(() -> coordinator.accept(source, message(source, "in-flight")));
            try {
                assertThat(gate.committing.await(5, TimeUnit.SECONDS)).isTrue();
                var queuedSource = source();
                var queued = callers.submit(() -> coordinator.accept(queuedSource, message(queuedSource, "queued")));
                awaitQueued(coordinator, 1);
                var stopping = callers.submit(coordinator::beginShutdown);
                assertUnavailable(queued); // Must not wait for the in-flight writer's coordinator lock.
                assertThat(stopping.isDone()).isFalse();
                assertThat(writing.isDone()).isFalse();
                gate.proceed.countDown();
                assertThat(writing.get(5, TimeUnit.SECONDS)).isEqualTo(source);
                stopping.get(5, TimeUnit.SECONDS);
                assertThat(count("message_source")).isOne();
                assertThat(coordinator.isReady()).isFalse();
                assertReason(() -> coordinator.accept(source(), message(source(), "stopped")), UNAVAILABLE);
            } finally {
                gate.proceed.countDown();
            }
        }
    }

    @Test
    void smppSuccessWaitsForCommit() throws Exception {
        var gate = new CommitGateSource();
        try (var pending = new PostgresqlPendingMessageStore(gate, 100);
             var coordinator = coordinator(pending, OutboundDlrPolicy.UNRESTRICTED);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            coordinator.start();
            var worker = new ResponseWorker();
            worker.setIngressCoordinator(coordinator);
            var source = source();
            var message = message(source, "smpp-durable");
            message.acked = true;
            var submit = new SubmitSm();
            submit.setSequenceNumber(42);
            var event = new InEvent<>(message, submit, 1, new Timestamp(1000));
            gate.block.set(true);
            var submission = callers.submit(() -> worker.enqueueIn(event));
            try {
                assertThat(gate.committing.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(worker.responses).isEmpty();
                assertThat(submission.isDone()).isFalse();
                assertThat(count("message_source")).isZero();
                gate.proceed.countDown();
                submission.get(5, TimeUnit.SECONDS);
                assertThat(worker.responses).singleElement().satisfies(response -> {
                    assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
                    assertThat(response.getSequenceNumber()).isEqualTo(42);
                    assertThat(response.getMessageId()).isEqualTo(event.pMsg.serial);
                });
                assertThat(count("message_source")).isOne();
            } finally {
                gate.proceed.countDown();
            }
        }
    }

    private static void assertUnavailable(Future<?> result) {
        assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(OutboundStorageException.class)
                .satisfies(failure -> assertThat(((OutboundStorageException) failure.getCause()).reason()).isEqualTo(UNAVAILABLE));
    }

    private static Object collector(DefaultOutboundCoordinator<?> coordinator) throws Exception {
        var field = DefaultOutboundCoordinator.class.getDeclaredField("admissionCoalescer");
        field.setAccessible(true);
        return field.get(coordinator);
    }

    private static int queued(DefaultOutboundCoordinator<?> coordinator) throws Exception {
        var collector = collector(coordinator);
        var monitor = collector.getClass().getDeclaredField("monitor");
        var waiting = collector.getClass().getDeclaredField("waiting");
        monitor.setAccessible(true);
        waiting.setAccessible(true);
        synchronized (monitor.get(collector)) {
            return ((java.util.Collection<?>) waiting.get(collector)).size();
        }
    }

    private static void awaitQueued(DefaultOutboundCoordinator<?> coordinator, int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queued(coordinator) != expected && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(queued(coordinator)).isEqualTo(expected);
    }

    @SuppressWarnings("unchecked")
    private static ManualCollectionClock installManualCollector(DefaultOutboundCoordinator<?> coordinator,
                                                               PostgresqlPendingMessageStore pending) throws Exception {
        var old = collector(coordinator);
        var type = old.getClass();
        for (String name : List.of("stop", "awaitStopped")) {
            var method = type.getDeclaredMethod(name);
            method.setAccessible(true);
            method.invoke(old);
        }
        var clock = new ManualCollectionClock();
        var write = DefaultOutboundCoordinator.class.getDeclaredMethod("admitGroup", PostgresqlPendingMessageStore.class, List.class);
        write.setAccessible(true);
        Function<List<Request>, List<Outcome>> writer = requests -> {
            try {
                return (List<Outcome>) write.invoke(coordinator, pending, requests);
            } catch (InvocationTargetException failure) {
                if (failure.getCause() instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new AssertionError(failure.getCause());
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        };
        var constructor = type.getDeclaredConstructor(Function.class, ScheduledExecutorService.class, LongSupplier.class);
        constructor.setAccessible(true);
        var field = DefaultOutboundCoordinator.class.getDeclaredField("admissionCoalescer");
        field.setAccessible(true);
        field.set(coordinator, constructor.newInstance(writer, clock.scheduler, (LongSupplier) clock.nanos::get));
        return clock;
    }

    private static final class ManualCollectionClock {
        private final AtomicLong nanos = new AtomicLong();
        private final List<CollectionTimer> timers = new ArrayList<>();
        private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);

        private ManualCollectionClock() throws Exception {
            when(scheduler.awaitTermination(anyLong(), any())).thenReturn(true);
            when(scheduler.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.NANOSECONDS))).thenAnswer(invocation -> {
                var cancelled = new AtomicBoolean();
                var future = mock(ScheduledFuture.class);
                when(future.cancel(false)).thenAnswer(ignored -> {
                    cancelled.set(true);
                    return true;
                });
                synchronized (timers) {
                    timers.add(new CollectionTimer(invocation.getArgument(0),
                            nanos.get() + (long) invocation.getArgument(1), cancelled));
                }
                return future;
            });
        }

        private void advance(long milliseconds) {
            nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(milliseconds));
            while (true) {
                CollectionTimer due;
                synchronized (timers) {
                    due = timers.stream().filter(timer -> timer.deadline() <= nanos.get()).findFirst().orElse(null);
                    if (due == null) {
                        return;
                    }
                    timers.remove(due);
                }
                if (!due.cancelled().get()) {
                    due.command().run();
                }
            }
        }
    }

    private record CollectionTimer(Runnable command, long deadline, AtomicBoolean cancelled) { }

    private static final class CommitGateSource extends PGSimpleDataSource {
        private final AtomicBoolean block = new AtomicBoolean();
        private final CountDownLatch committing = new CountDownLatch(1);
        private final CountDownLatch proceed = new CountDownLatch(1);

        @Override
        public Connection getConnection() throws java.sql.SQLException {
            var real = dataSource.getConnection();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("commit") && block.compareAndSet(true, false)) {
                            committing.countDown();
                            if (!proceed.await(10, TimeUnit.SECONDS)) {
                                throw new SQLTransientConnectionException("injected commit gate timeout");
                            }
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
        }
    }

    /** Real SMPP admission/response mapping; networking and filtering are outside this commit-boundary fixture. */
    private static final class ResponseWorker extends SmppServerWorker<StandardMessage> {
        private final List<SubmitSmResp> responses = new CopyOnWriteArrayList<>();

        private ResponseWorker() {
            keepOnRunning = true;
            logger = org.slf4j.LoggerFactory.getLogger(ResponseWorker.class);
            configurationProvider = mock(SendiumConfigurationProvider.class);
            when(configurationProvider.getPrpt(anyString(), anyString())).thenReturn("off");
        }

        @Override
        public InEvent<StandardMessage> handleBeforeInsertMessageFiltering(InEvent<StandardMessage> event) {
            return event;
        }

        @Override
        public void enqueueOut(Pdu response) {
            responses.add((SubmitSmResp) response);
        }
    }

    /** Disable only unrelated background polling; startup/recovery and admission are real. */
    @SuppressWarnings("unchecked")
    private static DefaultOutboundCoordinator<StandardMessage> coordinator(
            PostgresqlPendingMessageStore pending, OutboundDlrPolicy policy) throws Exception {
        var constructor = DefaultOutboundCoordinator.class.getDeclaredConstructor(PendingMessageStore.class,
                SelectedRouterStore.class, RoutedWorkStore.class, int.class, Clock.class, Supplier.class, OutboundDlrPolicy.class);
        constructor.setAccessible(true);
        Supplier<ScheduledExecutorService> noPolling = () -> mock(ScheduledExecutorService.class);
        return (DefaultOutboundCoordinator<StandardMessage>) constructor.newInstance(pending,
                new MemorySelectedRouterStore<>(pending, 100),
                new MemoryRoutedWorkStore<StandardMessage>(100, message -> pending.snapshot(message,
                        gr.cytech.sendium.core.storage.OutboundStage.Role.ROUTED_WORK)),
                100, Clock.systemUTC(), noPolling, policy);
    }
}
