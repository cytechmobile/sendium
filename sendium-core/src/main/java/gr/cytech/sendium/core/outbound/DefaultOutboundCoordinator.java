package gr.cytech.sendium.core.outbound;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.Assignment;
import gr.cytech.sendium.core.outbound.OutboundWork.Completed;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.Routed;
import gr.cytech.sendium.core.outbound.OutboundWork.Selected;
import gr.cytech.sendium.core.outbound.OutboundWork.SelectionId;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.outbound.OutboundWork.WorkId;
import gr.cytech.sendium.core.storage.OutboundStage;
import gr.cytech.sendium.core.storage.OutboundStage.Role;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import gr.cytech.sendium.core.storage.PendingMessageStore;
import gr.cytech.sendium.core.storage.RoutedWorkStore;
import gr.cytech.sendium.core.storage.SelectedRouterStore;
import gr.cytech.sendium.core.storage.file.FilePendingMessageStore;
import gr.cytech.sendium.core.storage.file.FileRoutedWorkStore;
import gr.cytech.sendium.core.storage.file.FileSelectedRouterStore;
import gr.cytech.sendium.core.storage.internal.IndexedMultipartSource;
import gr.cytech.sendium.core.storage.memory.MemoryRoutedWorkStore;
import gr.cytech.sendium.core.storage.pending.MultipartMembership;
import gr.cytech.sendium.core.storage.pending.PendingMultipartRecovery;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlAdmissionBatch;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlPendingMessageStore;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlRoutedWorkStore;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlSelectedRouterStore;
import gr.cytech.sendium.util.MessageTrace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.INVALID_TRANSITION;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNSUPPORTED;

/**
 * Coordinates volatile or durable outbound stages with indexed multipart recovery.
 * Durable downstream ownership is reconciled before pending reconstruction.
 * Handoff waits and callbacks on returned completion stages never run under the coordinator lock.
 */
public final class DefaultOutboundCoordinator<M extends StandardMessage> implements OutboundCoordinator<M> {
    private static final Logger logger = LoggerFactory.getLogger(DefaultOutboundCoordinator.class);
    private final PendingMessageStore<M> pending;
    private final SelectedRouterStore<M> router;
    private final RoutedWorkStore<M> routed;
    private final OutboundDlrPolicy dlrPolicy;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final Map<SelectionId, Context<M>> selections = new HashMap<>();
    private final Map<SourceId, Context<M>> sourceSelections = new HashMap<>();
    private final Map<WorkId, Execution<M>> executions = new HashMap<>();
    private final Set<Execution<M>> pendingReturns = new HashSet<>();
    private final Map<String, OutboundDlrPolicy.BlockReason> blockedDestinations = new HashMap<>();
    private final int recoveryBatchSize;
    private final Clock recoveryClock;
    private final Supplier<ScheduledExecutorService> recoverySchedulers;
    private PendingMultipartRecovery<M> multipartRecovery;
    private ScheduledExecutorService recoveryScheduler;
    private Lifecycle lifecycle = Lifecycle.NEW;
    private volatile boolean startupComplete;
    private volatile PostgresqlAdmissionCoalescer admissionCoalescer;

    public DefaultOutboundCoordinator(PendingMessageStore<M> pending, SelectedRouterStore<M> router, RoutedWorkStore<M> routed) {
        this(pending, router, routed, 100);
    }

    public DefaultOutboundCoordinator(PendingMessageStore<M> pending, SelectedRouterStore<M> router, RoutedWorkStore<M> routed,
                                      int recoveryBatchSize) {
        this(pending, router, routed, recoveryBatchSize, OutboundDlrPolicy.UNRESTRICTED);
    }

    public DefaultOutboundCoordinator(PendingMessageStore<M> pending, SelectedRouterStore<M> router, RoutedWorkStore<M> routed,
                                      int recoveryBatchSize, OutboundDlrPolicy dlrPolicy) {
        this(pending, router, routed, recoveryBatchSize, Clock.systemUTC(), () ->
                Executors.newSingleThreadScheduledExecutor(task -> {
                    var thread = new Thread(task, "outbound-pending-recovery");
                    thread.setDaemon(true);
                    return thread;
                }), dlrPolicy);
    }

    DefaultOutboundCoordinator(PendingMessageStore<M> pending, SelectedRouterStore<M> router, RoutedWorkStore<M> routed,
                               int recoveryBatchSize, Clock recoveryClock, Supplier<ScheduledExecutorService> recoverySchedulers) {
        this(pending, router, routed, recoveryBatchSize, recoveryClock, recoverySchedulers, OutboundDlrPolicy.UNRESTRICTED);
    }

    private DefaultOutboundCoordinator(PendingMessageStore<M> pending, SelectedRouterStore<M> router, RoutedWorkStore<M> routed,
                                       int recoveryBatchSize, Clock recoveryClock,
                                       Supplier<ScheduledExecutorService> recoverySchedulers, OutboundDlrPolicy dlrPolicy) {
        this.pending = Objects.requireNonNull(pending, "pending");
        this.router = Objects.requireNonNull(router, "router");
        this.routed = Objects.requireNonNull(routed, "routed");
        this.dlrPolicy = Objects.requireNonNull(dlrPolicy, "dlrAdmission|error|reason:missingPolicy");
        if (recoveryBatchSize <= 0) {
            throw new IllegalArgumentException("outboundConfiguration|error|reason:nonPositiveRecoveryBatchSize");
        }
        this.recoveryBatchSize = recoveryBatchSize;
        this.recoveryClock = Objects.requireNonNull(recoveryClock, "outboundConfiguration|error|reason:missingRecoveryClock");
        this.recoverySchedulers = Objects.requireNonNull(recoverySchedulers, "outboundConfiguration|error|reason:missingRecoverySchedulerFactory");
    }

    @Override
    public void start() {
        List<OutboundStage> attempted = new ArrayList<>();
        Throwable startupFailure = null;
        lock.lock();
        try {
            if (lifecycle == Lifecycle.RUNNING) {
                requireRunning(Role.PENDING);
                return;
            }
            if (lifecycle != Lifecycle.NEW) {
                throw invalid(Role.PENDING, "outboundStartup|error|reason:cannotRestart");
            }
            try {
                open(pending, Role.PENDING, attempted);
                open(router, Role.ROUTER_QUEUE, attempted);
                open(routed, Role.ROUTED_WORK, attempted);
                if (pending instanceof FilePendingMessageStore filePending) {
                    filePending.requireRoutedBackend(routed.status().durable());
                }
                if (pending instanceof PostgresqlPendingMessageStore postgresql) {
                    postgresql.requireRoutedBackend(routed instanceof PostgresqlRoutedWorkStore);
                }
                reconcileTerminalRouted();
                restoreAcceptedReservations();
                lifecycle = Lifecycle.RUNNING;
                if (pending.status().durable()) {
                    recoveryScheduler = Objects.requireNonNull(recoverySchedulers.get(), "outboundStartup|error|reason:missingRecoveryScheduler");
                    multipartRecovery = new PendingMultipartRecovery<>(pending, recoveryClock, recoveryScheduler, this::makeHeldReady);
                    multipartRecovery.reconstruct(recoveryBatchSize);
                }
                if (pending instanceof PostgresqlPendingMessageStore postgresql) {
                    admissionCoalescer = new PostgresqlAdmissionCoalescer(requests -> admitGroup(postgresql, requests));
                }
                startupComplete = true;
            } catch (RuntimeException | Error failure) {
                lifecycle = Lifecycle.CLOSED;
                startupFailure = failure;
            }
        } finally {
            lock.unlock();
        }
        if (startupFailure != null) {
            // A recovery callback may need our lock: stop/join its monitor outside the coordinator lock.
            try {
                stopRecovery();
            } catch (RuntimeException | Error cleanupFailure) {
                if (cleanupFailure != startupFailure) {
                    startupFailure.addSuppressed(cleanupFailure);
                }
            }
            for (OutboundStage stage : attempted.reversed()) {
                try {
                    stage.close();
                } catch (RuntimeException | Error cleanupFailure) {
                    if (cleanupFailure != startupFailure) {
                        startupFailure.addSuppressed(cleanupFailure);
                    }
                }
            }
            rethrow(startupFailure);
        }
    }

    @Override
    public Optional<PendingMultipartRecovery<M>> pendingMultipartRecovery() {
        lock.lock();
        try {
            return Optional.ofNullable(multipartRecovery);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean isReady() {
        if (!startupComplete) {
            return false;
        }
        lock.lock();
        try {
            return lifecycle == Lifecycle.RUNNING && pending.status().state() == OutboundStage.State.READY &&
                    router.status().state() == OutboundStage.State.READY && routed.status().state() == OutboundStage.State.READY &&
                    (admissionCoalescer == null || admissionCoalescer.isReady()) &&
                    (multipartRecovery == null || multipartRecovery.isReady());
        } finally {
            lock.unlock();
        }
    }

    private void open(OutboundStage stage, Role role, List<OutboundStage> attempted) {
        OutboundStage.Status status = stage.status();
        boolean supportedDurable = role == Role.PENDING && stage instanceof IndexedMultipartSource ||
                role == Role.ROUTER_QUEUE && stage instanceof FileSelectedRouterStore && pending.status().durable() ||
                role == Role.ROUTER_QUEUE && stage instanceof PostgresqlSelectedRouterStore && pending instanceof PostgresqlPendingMessageStore ||
                role == Role.ROUTED_WORK && stage instanceof FileRoutedWorkStore && pending.status().durable() ||
                role == Role.ROUTED_WORK && stage instanceof PostgresqlRoutedWorkStore && pending instanceof PostgresqlPendingMessageStore;
        if (status.durable() && !supportedDurable) {
            throw new OutboundStorageException(role, UNSUPPORTED, "outboundStartup|error|reason:unsupportedDurableStage");
        }
        if (status.state() != OutboundStage.State.NEW) {
            throw invalid(role, "outboundStartup|error|reason:stageAlreadyOpened");
        }
        attempted.add(stage);
        stage.open();
        if (stage.status().state() != OutboundStage.State.READY) {
            throw unavailable(role, "outboundStartup|error|reason:stageNotReady");
        }
    }

    private void reconcileTerminalRouted() {
        if (!(routed instanceof FileRoutedWorkStore) && !(routed instanceof PostgresqlRoutedWorkStore)) {
            return;
        }
        WorkId after = null;
        while (true) {
            List<WorkId> page = routed instanceof FileRoutedWorkStore fileRouted ?
                    fileRouted.terminalWorkAfter(after, recoveryBatchSize) :
                    ((PostgresqlRoutedWorkStore) routed).terminalWorkAfter(after, recoveryBatchSize);
            if (page.isEmpty()) {
                return;
            }
            for (WorkId id : page) {
                Completed completed = routed.complete(id);
                pending.complete(completed.sources());
                router.complete(completed.selection());
                routed.forget(completed.selection());
                after = id;
            }
        }
    }

    private void restoreAcceptedReservations() {
        if (!dlrPolicy.requiresRecoveryReservations()) {
            return;
        }
        long count = 0;
        SourceId after = null;
        while (true) {
            var page = pending.sourcesAfter(after, recoveryBatchSize);
            if (page.isEmpty()) {
                break;
            }
            for (SourceId source : page) {
                if (acceptedRequiresDlr(source)) {
                    count = Math.incrementExact(count);
                }
                after = source;
            }
        }
        // Empty coordinators may share an existing policy (embedded callers). They
        // have no recovered obligations and must not reinitialize that owner's ledger.
        if (count == 0 || !dlrPolicy.beginRecovery(count)) {
            return;
        }
        after = null;
        long restored = 0;
        while (true) {
            var page = pending.sourcesAfter(after, recoveryBatchSize);
            if (page.isEmpty()) {
                break;
            }
            for (SourceId source : page) {
                if (acceptedRequiresDlr(source)) {
                    dlrPolicy.restoreAccepted(source);
                    restored = Math.incrementExact(restored);
                }
                after = source;
            }
        }
        if (restored != count) {
            throw invalid(Role.PENDING, "dlrRecovery|error|reason:backlogChangedDuringRestoration");
        }
    }

    private boolean acceptedRequiresDlr(SourceId source) {
        return pending.find(source).orElseThrow(() ->
                invalid(Role.PENDING, "dlrRecovery|error|reason:acceptedSourceNotRetained")).dlrReturnMetadata != null;
    }

    @Override
    public void beginShutdown() {
        stopAdmissions();
        lock.lock();
        try {
            if (lifecycle == Lifecycle.RUNNING) {
                lifecycle = Lifecycle.SHUTTING_DOWN;
                changed.signalAll();
            } else if (lifecycle == Lifecycle.NEW) {
                throw unavailable(Role.PENDING, "outboundShutdown|error|reason:notStarted");
            }
        } finally {
            lock.unlock();
        }
        stopAdmissions(); // Also covers a concurrent start that installed the collector while we waited.
        awaitAdmissions();
        stopRecovery();
    }

    @Override
    public SourceId accept(SourceId source, M message) {
        return accept(source, message, false);
    }

    private SourceId accept(SourceId source, M message, boolean held) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(message, "message");
        var coalescer = admissionCoalescer;
        if (!held && coalescer != null) {
            StandardMessage snapshot;
            try {
                snapshot = ((PostgresqlPendingMessageStore) pending).snapshot(message, Role.PENDING);
            } catch (OutboundStorageException unsupported) {
                // Preserve idempotent replay/capacity precedence even for an uncapturable duplicate.
                return acceptDirect(source, message, false);
            }
            return coalescer.admit(new PostgresqlAdmissionBatch.Request(source, snapshot, false));
        }
        return acceptDirect(source, message, held);
    }

    private SourceId acceptDirect(SourceId source, M message, boolean held) {
        lock.lock();
        try {
            requireRunning(Role.PENDING);
            return admitProtected(source, message, () -> {
                if (sourceSelections.containsKey(source)) {
                    return source;
                }
                SourceId accepted = held ? pending.admitHeld(source, message) : pending.admit(source, message);
                if (!source.equals(accepted)) {
                    throw new OutboundStorageException(Role.PENDING, OutboundStorageException.Reason.OWNERSHIP_CONFLICT,
                            "outboundAdmission|error|reason:sourceHandleNotConfirmed");
                }
                return accepted;
            });
        } finally {
            lock.unlock();
        }
    }

    @Override
    public SourceId acceptHeld(SourceId source, M message) {
        return accept(source, message, true);
    }

    @Override
    public MultipartMembership acceptPart(SourceId source, M message, Duration timeout) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(timeout, "timeout");
        lock.lock();
        try {
            requireRunning(Role.PENDING);
            return admitProtected(source, message, () -> {
                MultipartMembership accepted;
                if (sourceSelections.containsKey(source)) {
                    accepted = pending.findMultipart(source)
                            .orElseThrow(() -> invalid(Role.PENDING, "outboundAdmission|error|reason:multipartSourceNotRetained"));
                } else {
                    accepted = pending.admitPart(source, message, timeout);
                }
                if (accepted == null || !source.equals(accepted.source())) {
                    throw new OutboundStorageException(Role.PENDING, OutboundStorageException.Reason.OWNERSHIP_CONFLICT,
                            "outboundAdmission|error|reason:multipartMembershipNotConfirmed");
                }
                return accepted;
            });
        } finally {
            lock.unlock();
        }
    }

    private <T> T admitProtected(SourceId source, M message, Supplier<T> admission) {
        var reservation = Objects.requireNonNull(dlrPolicy.reserveAdmission(source, message),
                "dlrAdmission|error|reason:missingReservation");
        try {
            return admission.get();
        } catch (RuntimeException | Error failure) {
            rollbackAdmission(source, reservation, failure);
            throw failure;
        }
    }

    private void rollbackAdmission(SourceId source, OutboundDlrPolicy.Reservation reservation, Throwable failure) {
        if (reservation != OutboundDlrPolicy.Reservation.UNCHANGED) {
            try {
                // An exception may follow publication. Only a ready store can establish absence.
                // No memory-owner lock is held during these reads.
                if (pending.status().state() == OutboundStage.State.READY &&
                        pending.find(source).isEmpty() && pending.status().state() == OutboundStage.State.READY) {
                    reservation.rollback();
                }
            } catch (RuntimeException | Error readbackFailure) {
                if (readbackFailure != failure) {
                    failure.addSuppressed(readbackFailure);
                }
            }
        }
    }

    private List<PostgresqlAdmissionBatch.Outcome> admitGroup(PostgresqlPendingMessageStore postgresql,
                                                             List<PostgresqlAdmissionBatch.Request> requests) {
        lock.lock();
        var reservations = new ArrayList<>(java.util.Collections.nCopies(requests.size(), OutboundDlrPolicy.Reservation.UNCHANGED));
        try {
            requireRunning(Role.PENDING);
            var outcomes = new ArrayList<PostgresqlAdmissionBatch.Outcome>();
            var storageRequests = new ArrayList<PostgresqlAdmissionBatch.Request>();
            var storageIndices = new ArrayList<Integer>();
            for (int index = 0; index < requests.size(); index++) {
                var request = requests.get(index);
                if (sourceSelections.containsKey(request.source())) {
                    try {
                        reservations.set(index, Objects.requireNonNull(dlrPolicy.reserveAdmission(request.source(), request.message()),
                                "dlrAdmission|error|reason:missingReservation"));
                        outcomes.add(new PostgresqlAdmissionBatch.Outcome(request.source(), null));
                    } catch (OutboundStorageException rejected) {
                        outcomes.add(new PostgresqlAdmissionBatch.Outcome(request.source(), rejected));
                    }
                } else {
                    outcomes.add(null);
                    storageRequests.add(request);
                    storageIndices.add(index);
                }
            }
            if (!storageRequests.isEmpty()) {
                var committed = PostgresqlAdmissionBatch.admit(postgresql, storageRequests, (index, request) ->
                        reservations.set(storageIndices.get(index), Objects.requireNonNull(
                                dlrPolicy.reserveAdmission(request.source(), request.message()),
                                "dlrAdmission|error|reason:missingReservation")));
                for (int index = 0; index < committed.size(); index++) {
                    outcomes.set(storageIndices.get(index), committed.get(index));
                }
            }
            for (int index = 0; index < requests.size(); index++) {
                var outcome = outcomes.get(index);
                if (outcome.failure() != null) {
                    rollbackAdmission(outcome.source(), reservations.get(index), outcome.failure());
                }
            }
            return List.copyOf(outcomes);
        } catch (RuntimeException | Error failure) {
            for (int index = 0; index < reservations.size(); index++) {
                rollbackAdmission(requests.get(index).source(), reservations.get(index), failure);
            }
            throw failure;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void makeHeldReady(Set<SourceId> sources, M message) {
        lock.lock();
        try {
            requireActive(Role.PENDING);
            pending.makeHeldReady(sources, message);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int selectToRouter(int limit) {
        lock.lock();
        try {
            requireRunning(Role.ROUTER_QUEUE);
            return router.selectToRouter(limit);
        } finally {
            changed.signalAll();
            lock.unlock();
        }
    }

    @Override
    public Optional<Selected<M>> takeForRouting(Duration timeout) throws InterruptedException {
        long remaining = timeoutNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (true) {
                requireRunning(Role.ROUTER_QUEUE);
                Optional<Selected<M>> next = router.take(Duration.ZERO);
                if (next.isPresent()) {
                    Selected<M> selected = next.orElseThrow();
                    Context<M> context = selections.get(selected.id());
                    if (context == null) {
                        if (selected.sources().stream().anyMatch(sourceSelections::containsKey)) {
                            router.release(selected);
                            throw invalid(Role.ROUTER_QUEUE, "Source is already owned by another selection");
                        }
                        context = new Context<>(selected);
                        selections.put(context.id, context);
                        for (SourceId source : context.sources) {
                            sourceSelections.put(source, context);
                        }
                    }
                    if (context.routingTaken || context.assignment != null || context.finishing ||
                            !context.sources.equals(selected.sources())) {
                        router.release(selected);
                        throw invalid(Role.ROUTER_QUEUE, "Selected store returned work already owned by another lifecycle step");
                    }
                    context.routingTake = selected;
                    context.routingTaken = true;
                    return next;
                }
                if (remaining <= 0) {
                    return Optional.empty();
                }
                remaining = changed.awaitNanos(remaining);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void requeueForRouting(Selected<M> selected) {
        Objects.requireNonNull(selected, "selected");
        lock.lock();
        try {
            requireActive(Role.ROUTER_QUEUE);
            Context<M> context = context(selected.id());
            if (context.assignment != null || context.finishing) {
                throw invalid(Role.ROUTER_QUEUE, "Work transitioning to a destination or completion cannot be returned to routing");
            }
            if (context.lastRoutingReturn == selected) {
                return;
            }
            if (!context.routingTaken || context.routingTake != selected) {
                throw invalid(Role.ROUTER_QUEUE, "Only the current routing take can be returned");
            }
            router.release(selected);
            context.routingTaken = false;
            context.lastRoutingReturn = selected;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Routed<M> recordToRouted(Selected<M> selected, Destination<M> destination) {
        Objects.requireNonNull(selected, "selected");
        Objects.requireNonNull(destination, "destination");
        lock.lock();
        try {
            requireActive(Role.ROUTER_QUEUE);
            Context<M> context = context(selected.id());
            if (context.routingTake != selected || context.finishing ||
                    (!context.routingTaken && context.assignment == null)) {
                throw invalid(Role.ROUTER_QUEUE, "Routing requires the current take owned by this coordinator");
            }
            if (context.assignment == null) {
                context.assignment = new Assignment<>(context.id, context.sources, destination);
            } else if (!context.assignment.destination().name().equals(destination.name())) {
                throw invalid(Role.ROUTED_WORK, "A routing retry cannot change the recorded destination intent");
            }
            final Routed<M> result = routed.record(context.assignment);
            registerAssignment(context, result);
            if (!context.markedRouted) {
                router.markRouted(context.id);
                context.markedRouted = true;
                context.routingTaken = false;
            }
            return result;
        } finally {
            changed.signalAll();
            lock.unlock();
        }
    }

    @Override
    public Optional<Routed<M>> takeFromRouted(String destination, Duration timeout) throws InterruptedException {
        Objects.requireNonNull(destination, "destination");
        if (destination.isBlank()) {
            throw new IllegalArgumentException("Destination must not be blank");
        }
        long remaining = timeoutNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (true) {
                requireRunning(Role.ROUTED_WORK);
                var returns = pendingReturns.iterator();
                while (returns.hasNext()) {
                    Execution<M> execution = returns.next();
                    if (execution.deferring) {
                        routed.defer(execution.take);
                        retireDeferred(execution);
                    } else {
                        routed.release(execution.take);
                    }
                    execution.take = null;
                    returns.remove();
                }
                Optional<Routed<M>> next = routed.take(destination, Duration.ZERO);
                if (next.isPresent()) {
                    Routed<M> taken = next.orElseThrow();
                    Execution<M> execution;
                    try {
                        execution = registerTaken(taken);
                    } catch (RuntimeException failure) {
                        try {
                            routed.release(taken);
                        } catch (RuntimeException releaseFailure) {
                            if (releaseFailure != failure) {
                                failure.addSuppressed(releaseFailure);
                            }
                        }
                        throw failure;
                    }
                    execution.take = taken;
                    if (!execution.context.markedRouted) {
                        pendingReturns.add(execution);
                        routed.release(taken);
                        execution.take = null;
                        pendingReturns.remove(execution);
                        throw unavailable(Role.ROUTER_QUEUE, "Retry the unfinished routing transition before dispatch");
                    }
                    try {
                        protectProvider(execution.context, taken.message());
                    } catch (OutboundDlrPolicy.Blocked blocked) {
                        execution.deferring = true;
                        pendingReturns.add(execution);
                        routed.defer(taken);
                        retireDeferred(execution);
                        execution.take = null;
                        execution.exposed = false;
                        pendingReturns.remove(execution);
                        return Optional.empty();
                    }
                    execution.exposed = true;
                    return next;
                }
                if (remaining <= 0) {
                    return Optional.empty();
                }
                remaining = changed.awaitNanos(remaining);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean enforcesDlrPolicy(OutboundDlrPolicy policy) {
        return dlrPolicy == policy && (policy == OutboundDlrPolicy.UNRESTRICTED ||
                routed instanceof FileRoutedWorkStore || routed instanceof PostgresqlRoutedWorkStore || routed instanceof MemoryRoutedWorkStore<?>);
    }

    @Override
    public Optional<Consumer<M>> providerPreparation(WorkId work) {
        Objects.requireNonNull(work, "dlrProvider|error|reason:missingWork");
        if (dlrPolicy == OutboundDlrPolicy.UNRESTRICTED) {
            return Optional.empty();
        }
        return Optional.of(message -> {
            lock.lock();
            try {
                requireActive(Role.ROUTED_WORK);
                var execution = execution(work);
                if (!execution.exposed || execution.take == null || execution.context.destinationCompleted) {
                    throw invalid(Role.ROUTED_WORK, "dlrProvider|error|reason:executionNotActive");
                }
                protectProvider(execution.context, message);
            } finally {
                lock.unlock();
            }
        });
    }

    private void protectProvider(Context<M> context, M message) {
        if (dlrPolicy == OutboundDlrPolicy.UNRESTRICTED) {
            return;
        }
        identifyDlrSources(context);
        // Preserve per-ingress counting for mixed multipart requests. If filters introduce
        // a receipt where no source originally requested one, protect the contributing set.
        Set<SourceId> required = context.dlrSources.isEmpty() && message.dlrReturnMetadata != null ?
                context.sources : context.dlrSources;
        try {
            dlrPolicy.prepareProvider(message.serial, required, context.dlrSources);
            context.blockedReason = null;
            if (!required.isEmpty()) {
                blockedDestinations.remove(executions.get(context.workId).destination);
            }
        } catch (OutboundDlrPolicy.Blocked blocked) {
            String destination = executions.get(context.workId).destination;
            if (context.blockedReason != blocked.blockReason() && blockedDestinations.get(destination) != blocked.blockReason()) {
                if (blocked.blockReason() == OutboundDlrPolicy.BlockReason.DISABLED) {
                    logger.warn("dlrProvider|blocked|workId:{}|gatewayMsgId:{}|reason:disabled|action:enableDlrHandling",
                            context.workId.value(), MessageTrace.value(message.serial));
                } else {
                    logger.warn("dlrProvider|blocked|workId:{}|gatewayMsgId:{}|reason:{}|requiredSources:{}|maxTrackedSubmissions:{}|action:{}",
                            context.workId.value(), MessageTrace.value(message.serial), blocked.blockReason(),
                            blocked.required(), blocked.maximum(),
                            blocked.blockReason() == OutboundDlrPolicy.BlockReason.MAXIMUM_TOO_SMALL ?
                                    "increaseMaxTrackedSubmissions" : "waitForCapacity");
                }
                context.blockedReason = blocked.blockReason();
            }
            blockedDestinations.put(destination, blocked.blockReason());
            throw blocked;
        }
    }

    private void identifyDlrSources(Context<M> context) {
        if (context.dlrSources == null) {
            var required = new HashSet<SourceId>();
            for (SourceId source : context.sources) {
                if (acceptedRequiresDlr(source)) {
                    required.add(source);
                }
            }
            context.dlrSources = Set.copyOf(required);
        }
    }

    @Override
    public void returnToRouted(Routed<M> taken) {
        Objects.requireNonNull(taken, "taken");
        lock.lock();
        try {
            requireActive(Role.ROUTED_WORK);
            Execution<M> execution = execution(taken.id());
            if (execution.context.finishing) {
                throw invalid(Role.ROUTED_WORK, "Terminal work cannot be redispatched");
            }
            if (execution.lastReturn == taken) {
                return;
            }
            if (execution.take != taken) {
                throw invalid(Role.ROUTED_WORK, "Only the current destination take can be returned");
            }
            routed.release(taken);
            execution.take = null;
            execution.exposed = false;
            execution.lastReturn = taken;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void deferFromRouted(Routed<M> taken) {
        Objects.requireNonNull(taken, "routedDefer|error|reason:missingTake");
        lock.lock();
        try {
            requireActive(Role.ROUTED_WORK);
            var execution = execution(taken.id());
            if (execution.context.finishing || execution.take != taken) {
                throw invalid(Role.ROUTED_WORK, "routedDefer|error|reason:notCurrentTake");
            }
            execution.deferring = true;
            pendingReturns.add(execution);
            routed.defer(taken);
            retireDeferred(execution);
            pendingReturns.remove(execution);
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void retireDeferred(Execution<M> execution) {
        execution.take = null;
        execution.exposed = false;
        execution.deferring = false;
        if (routed instanceof FileRoutedWorkStore || routed instanceof PostgresqlRoutedWorkStore) {
            // Durable ownership can be reconstructed on the next take. Keeping these contexts
            // would gradually hydrate the entire backlog despite the bounded store window.
            var context = execution.context;
            executions.remove(context.workId);
            context.sources.forEach(sourceSelections::remove);
            selections.remove(context.id);
        }
    }

    @Override
    public CompletionStage<Void> complete(WorkId id, CompletionStage<Void> requiredHandoff) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(requiredHandoff, "requiredHandoff");
        Context<M> context;
        Attempt attempt;
        lock.lock();
        try {
            requireActive(Role.ROUTED_WORK);
            Execution<M> execution = executions.get(id);
            if (execution == null) {
                return CompletableFuture.completedStage(null);
            }
            context = execution.context;
            if (!context.finishing && (execution.take == null || !execution.exposed)) {
                throw invalid(Role.ROUTED_WORK, "Completion requires a destination take");
            }
            if (context.attempt != null) {
                return context.attempt.view;
            }
            context.finishing = true;
            attempt = new Attempt();
            context.attempt = attempt;
        } finally {
            lock.unlock();
        }
        awaitHandoff(context, attempt, requiredHandoff);
        return attempt.view;
    }

    @Override
    public CompletionStage<Void> discard(SelectionId id, CompletionStage<Void> requiredHandoff) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(requiredHandoff, "requiredHandoff");
        Context<M> context;
        Attempt attempt;
        lock.lock();
        try {
            requireActive(Role.ROUTER_QUEUE);
            context = selections.get(id);
            if (context == null) {
                return CompletableFuture.completedStage(null);
            }
            if (context.assignment != null || !context.routingTaken) {
                throw invalid(Role.ROUTER_QUEUE, "Only taken, unassigned routing work can be discarded");
            }
            if (context.attempt != null) {
                return context.attempt.view;
            }
            context.finishing = true;
            attempt = new Attempt();
            context.attempt = attempt;
        } finally {
            lock.unlock();
        }
        awaitHandoff(context, attempt, requiredHandoff);
        return attempt.view;
    }

    private void awaitHandoff(Context<M> context, Attempt attempt, CompletionStage<Void> handoff) {
        if (context.handoffAccepted) {
            finish(context, attempt, null);
        } else {
            try {
                handoff.whenComplete((ignored, failure) -> finish(context, attempt, failure));
            } catch (RuntimeException | Error failure) {
                finish(context, attempt, failure);
            }
        }
    }

    private void finish(Context<M> context, Attempt attempt, Throwable failure) {
        Throwable outcome = failure;
        lock.lock();
        try {
            if (context.attempt != attempt) {
                return;
            }
            if (outcome == null) {
                context.handoffAccepted = true;
                try {
                    cleanup(context);
                } catch (RuntimeException | Error cleanupFailure) {
                    outcome = cleanupFailure;
                }
            }
            context.attempt = null;
        } finally {
            lock.unlock();
        }
        if (outcome == null) {
            attempt.result.complete(null);
        } else {
            attempt.result.completeExceptionally(outcome);
        }
    }

    private void cleanup(Context<M> context) {
        if (dlrPolicy != OutboundDlrPolicy.UNRESTRICTED) {
            // Cache before any uncertain deletion so a retry never infers requirements from absence.
            identifyDlrSources(context);
        }
        if (context.workId != null && !context.destinationCompleted) {
            Completed completed;
            if (pending instanceof PostgresqlPendingMessageStore postgresqlPending &&
                    router instanceof PostgresqlSelectedRouterStore postgresqlSelected &&
                    routed instanceof PostgresqlRoutedWorkStore postgresqlRouted) {
                completed = postgresqlRouted.completeAndForget(context.workId, context.id, context.sources,
                        postgresqlPending, postgresqlSelected);
                context.pendingCompleted = true;
                context.selectedCompleted = true;
                context.routedForgotten = true;
            } else {
                completed = routed.complete(context.workId);
            }
            if (!completed.selection().equals(context.id) || !completed.sources().equals(context.sources)) {
                throw invalid(Role.ROUTED_WORK, "Completion does not match owned source identities");
            }
            context.destinationCompleted = true;
            executions.get(context.workId).take = null;
        }
        if (!context.pendingCompleted) {
            pending.complete(context.sources);
            context.pendingCompleted = true;
        }
        if (!context.selectedCompleted) {
            router.complete(context.id);
            context.selectedCompleted = true;
        }
        if (context.workId != null && !context.routedForgotten) {
            routed.forget(context.id);
            context.routedForgotten = true;
        }
        dlrPolicy.releaseOutbound(context.sources, context.dlrSources == null ? Set.of() : context.dlrSources);
        if (context.workId != null) {
            pendingReturns.remove(executions.remove(context.workId));
        }
        context.sources.forEach(sourceSelections::remove);
        selections.remove(context.id);
    }

    @Override
    public void close() {
        stopAdmissions();
        lock.lock();
        try {
            if (lifecycle == Lifecycle.CLOSED) {
                return;
            }
            if (lifecycle == Lifecycle.NEW) {
                lifecycle = Lifecycle.CLOSED;
                return;
            }
            lifecycle = Lifecycle.SHUTTING_DOWN;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        stopAdmissions();
        awaitAdmissions();
        stopRecovery();
        lock.lock();
        try {
            if (lifecycle == Lifecycle.CLOSED) {
                return;
            }
            for (Context<M> context : selections.values()) {
                if (context.attempt != null || (context.finishing && context.handoffAccepted)) {
                    throw unavailable(Role.ROUTED_WORK, "outboundShutdown|error|reason:unresolvedHandoffOrCleanup");
                }
                if (context.assignment != null && !context.markedRouted) {
                    throw unavailable(Role.ROUTER_QUEUE, "outboundShutdown|error|reason:unfinishedRoutingTransition");
                }
            }
            for (Context<M> context : selections.values()) {
                if (context.routingTaken) {
                    router.release(context.routingTake);
                    context.routingTaken = false;
                }
            }
            for (Execution<M> execution : executions.values()) {
                if (execution.take != null) {
                    routed.release(execution.take);
                    execution.take = null;
                }
            }
            Throwable failure = null;
            for (OutboundStage stage : List.of(routed, router, pending)) {
                try {
                    stage.close();
                } catch (RuntimeException | Error closeFailure) {
                    if (failure == null) {
                        failure = closeFailure;
                    } else if (failure != closeFailure) {
                        failure.addSuppressed(closeFailure);
                    }
                }
            }
            lifecycle = Lifecycle.CLOSED;
            selections.clear();
            sourceSelections.clear();
            executions.clear();
            pendingReturns.clear();
            blockedDestinations.clear();
            if (failure != null) {
                rethrow(failure);
            }
        } finally {
            lock.unlock();
        }
    }

    private void stopRecovery() {
        PendingMultipartRecovery<M> recovery;
        ScheduledExecutorService scheduler;
        lock.lock();
        try {
            recovery = multipartRecovery;
            scheduler = recoveryScheduler;
        } finally {
            lock.unlock();
        }
        // Never hold our lock while acquiring recovery's monitor: its publisher calls back into us.
        Throwable failure = null;
        if (recovery != null) {
            try {
                recovery.close();
            } catch (RuntimeException | Error closeFailure) {
                failure = closeFailure;
            }
        }
        if (scheduler != null) {
            try {
                scheduler.shutdown();
            } catch (RuntimeException | Error closeFailure) {
                if (failure == null) {
                    failure = closeFailure;
                } else if (failure != closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
        }
        if (failure != null) {
            rethrow(failure);
        }
    }

    private void stopAdmissions() {
        var coalescer = admissionCoalescer;
        if (coalescer != null) {
            coalescer.stop();
        }
    }

    private void awaitAdmissions() {
        var coalescer = admissionCoalescer;
        if (coalescer != null) {
            coalescer.awaitStopped();
        }
    }

    private static void rethrow(Throwable failure) {
        if (failure instanceof RuntimeException runtimeFailure) {
            throw runtimeFailure;
        }
        throw (Error) failure;
    }

    private Execution<M> registerAssignment(Context<M> context, Routed<M> result) {
        if (!result.selection().equals(context.id) || !result.destination().equals(context.assignment.destination().name()) ||
                (context.workId != null && !context.workId.equals(result.id()))) {
            throw invalid(Role.ROUTED_WORK, "Recorded work does not match the routing intent");
        }
        Execution<M> existing = executions.get(result.id());
        if (existing != null) {
            if (existing.context != context || !existing.destination.equals(result.destination())) {
                throw invalid(Role.ROUTED_WORK, "Work identity is already owned by another assignment");
            }
            return existing;
        }
        Execution<M> execution = new Execution<>(context, result.destination());
        executions.put(result.id(), execution);
        context.workId = result.id();
        return execution;
    }

    private Execution<M> registerTaken(Routed<M> taken) {
        Execution<M> execution = executions.get(taken.id());
        if (execution == null && (routed instanceof FileRoutedWorkStore || routed instanceof PostgresqlRoutedWorkStore) &&
                !selections.containsKey(taken.selection())) {
            Set<SourceId> sources = routed instanceof FileRoutedWorkStore fileRouted ? fileRouted.sourcesFor(taken.id()) :
                    ((PostgresqlRoutedWorkStore) routed).sourcesFor(taken.id());
            Context<M> restored = new Context<>(new Selected<>(taken.selection(), sources, taken.message()));
            for (SourceId source : restored.sources) {
                if (sourceSelections.containsKey(source)) {
                    throw invalid(Role.ROUTED_WORK, "routedRecovery|error|reason:conflictingRuntimeOwner");
                }
            }
            restored.workId = taken.id();
            restored.markedRouted = true;
            selections.put(restored.id, restored);
            restored.sources.forEach(source -> sourceSelections.put(source, restored));
            execution = new Execution<>(restored, taken.destination());
            executions.put(taken.id(), execution);
        }
        if (execution == null) {
            Context<M> context = context(taken.selection());
            if (context.assignment == null || context.workId != null) {
                throw invalid(Role.ROUTED_WORK, "No routing intent owns this work");
            }
            execution = registerAssignment(context, taken);
        }
        if (!execution.context.id.equals(taken.selection()) || !execution.destination.equals(taken.destination()) ||
                execution.take != null || execution.context.finishing) {
            throw invalid(Role.ROUTED_WORK, "Destination store returned work already owned by another lifecycle step");
        }
        return execution;
    }

    private Context<M> context(SelectionId id) {
        Context<M> context = selections.get(Objects.requireNonNull(id, "selection"));
        if (context == null) {
            throw invalid(Role.ROUTER_QUEUE, "Selection is not owned by this coordinator");
        }
        return context;
    }

    private Execution<M> execution(WorkId id) {
        Execution<M> execution = executions.get(Objects.requireNonNull(id, "work"));
        if (execution == null) {
            throw invalid(Role.ROUTED_WORK, "Work is not owned by this coordinator");
        }
        return execution;
    }

    private void requireRunning(Role role) {
        if (lifecycle != Lifecycle.RUNNING) {
            throw unavailable(role, "outboundLifecycle|error|reason:notAcceptingNewWork");
        }
        if (admissionCoalescer != null && !admissionCoalescer.isReady()) {
            throw unavailable(role, "outboundLifecycle|error|reason:admissionNotReady");
        }
        if (multipartRecovery != null && !multipartRecovery.isReady()) {
            throw unavailable(role, "outboundLifecycle|error|reason:pendingRecoveryNotReady");
        }
    }

    private void requireActive(Role role) {
        if (lifecycle != Lifecycle.RUNNING && lifecycle != Lifecycle.SHUTTING_DOWN) {
            throw unavailable(role, "Coordinator is not active");
        }
    }

    private static OutboundStorageException invalid(Role role, String message) {
        return new OutboundStorageException(role, INVALID_TRANSITION, message);
    }

    private static OutboundStorageException unavailable(Role role, String message) {
        return new OutboundStorageException(role, UNAVAILABLE, message);
    }

    private static long timeoutNanos(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("Timeout must not be negative");
        }
        try {
            return timeout.toNanos();
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    private enum Lifecycle {
        NEW, RUNNING, SHUTTING_DOWN, CLOSED
    }

    private static final class Attempt {
        private final CompletableFuture<Void> result = new CompletableFuture<>();
        private final CompletionStage<Void> view = result.minimalCompletionStage();
    }

    private static final class Context<M extends StandardMessage> {
        private final SelectionId id;
        private final Set<SourceId> sources;
        private Selected<M> routingTake;
        private Selected<M> lastRoutingReturn;
        private boolean routingTaken;
        private Assignment<M> assignment;
        private WorkId workId;
        private boolean markedRouted;
        private boolean finishing;
        private boolean handoffAccepted;
        private boolean routedForgotten;
        private boolean destinationCompleted;
        private boolean pendingCompleted;
        private boolean selectedCompleted;
        private Set<SourceId> dlrSources;
        private OutboundDlrPolicy.BlockReason blockedReason;
        private Attempt attempt;

        private Context(Selected<M> selected) {
            this.id = selected.id();
            this.sources = selected.sources();
        }
    }

    private static final class Execution<M extends StandardMessage> {
        private final Context<M> context;
        private final String destination;
        private Routed<M> take;
        private Routed<M> lastReturn;
        private boolean exposed;
        private boolean deferring;

        private Execution(Context<M> context, String destination) {
            this.context = context;
            this.destination = destination;
        }
    }
}
