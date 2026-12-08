package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.ExecutionId;
import gr.cytech.sendium.core.outbound.OutboundWork.Selected;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import gr.cytech.sendium.core.storage.SelectedRouterStore;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static gr.cytech.sendium.core.storage.OutboundStage.Role.ROUTER_QUEUE;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.INVALID_TRANSITION;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNSUPPORTED;

/** Committed selected snapshots with a bounded, exclusively claimed runtime routing window. */
public final class PostgresqlSelectedRouterStore implements SelectedRouterStore<StandardMessage> {
    private final PostgresqlPendingMessageStore pending;
    private final int capacity;
    private final Clock clock;
    private final UUID claimOwner = UUID.randomUUID();
    private final PostgresqlSelectedSnapshotCodec codec = new PostgresqlSelectedSnapshotCodec();
    private final Map<ExecutionId, Entry> active = new HashMap<>();
    private final ArrayDeque<Entry> ready = new ArrayDeque<>();
    private State state = State.NEW;

    public PostgresqlSelectedRouterStore(PostgresqlPendingMessageStore pending, int capacity) {
        this(pending, capacity, Clock.systemUTC());
    }

    public PostgresqlSelectedRouterStore(PostgresqlPendingMessageStore pending, int capacity, Clock clock) {
        this.pending = Objects.requireNonNull(pending, "pending");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (capacity <= 0) {
            throw new IllegalArgumentException("selectedConfiguration|error|reason:nonPositiveCapacity");
        }
        this.capacity = capacity;
    }

    @Override
    public void open() {
        pending.measured("selected_open", () -> {
            if (state == State.READY) {
                requireReady();
                return null;
            }
            if (state != State.NEW) {
                throw invalid("cannotReopen");
            }
            try {
                pending.attachSelector(this);
                state = State.READY;
                refill();
            } catch (RuntimeException failure) {
                state = State.FAILED;
                throw failure;
            }
            return null;
        });
    }

    @Override
    public Status status() {
        pending.selectionLock().lock();
        try {
            State effective = state == State.READY && pending.status().state() != State.READY ? State.FAILED : state;
            return new Status("postgresql", true, effective);
        } finally {
            pending.selectionLock().unlock();
        }
    }

    @Override
    public int selectToRouter(int limit) {
        return pending.measured("selected_select", () -> {
            if (limit <= 0) {
                throw new IllegalArgumentException("selectedSelection|error|reason:nonPositiveLimit");
            }
            requireReady();
            refill();
            int space = Math.min(limit, capacity - active.size());
            if (space == 0) {
                return 0;
            }
            var published = pending.database.transaction(ROUTER_QUEUE, "selectedPublication", connection -> {
                var batch = pending.prepareBatch(connection, clock.instant(), space);
                if (batch.isEmpty()) {
                    return batch;
                }
                try (var statement = connection.prepareStatement("""
                        UPDATE sendium.message_execution
                        SET status = 'SELECTED', selected_snapshot = ?, claim_owner = ?
                        WHERE execution_id = ? AND status = 'ACCEPTED'
                        """)) {
                    for (var selected : batch) {
                        statement.setBytes(1, codec.encode(selected.message(), selected.sources()));
                        statement.setObject(2, claimOwner);
                        statement.setObject(3, selected.id().value());
                        statement.addBatch();
                    }
                    int[] counts = statement.executeBatch();
                    if (counts.length != batch.size()) {
                        throw corrupt("incompleteReadyBatch");
                    }
                    for (int count : counts) {
                        if (count != 1 && count != Statement.SUCCESS_NO_INFO) {
                            throw corrupt("missingReadyExecution");
                        }
                    }
                }
                return batch;
            });
            // No selected runtime projection is published before the entire bounded batch commits.
            install(published);
            pending.selectionChanged().signalAll();
            return published.size();
        });
    }

    @Override
    public Optional<Selected<StandardMessage>> take(Duration timeout) throws InterruptedException {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("selectedTake|error|reason:negativeTimeout");
        }
        long started = System.nanoTime();
        Throwable outcome = null;
        try {
            return takeSelected(timeout);
        } catch (InterruptedException | RuntimeException | Error failure) {
            outcome = failure;
            throw failure;
        } finally {
            pending.recordOperation("selected_take", started, outcome == null ? "success" : "error",
                    outcome == null ? "NONE" : outcome instanceof OutboundStorageException storage ? storage.reason().name() : "OTHER");
        }
    }

    private Optional<Selected<StandardMessage>> takeSelected(Duration timeout) throws InterruptedException {
        long remaining;
        try {
            remaining = timeout.toNanos();
        } catch (ArithmeticException overflow) {
            remaining = Long.MAX_VALUE;
        }
        pending.selectionLock().lockInterruptibly();
        try {
            while (true) {
                requireReady();
                if (ready.isEmpty()) {
                    refill();
                }
                Entry entry = ready.peekFirst();
                if (entry != null) {
                    entry.inFlight = new Selected<>(entry.selected.id(), entry.selected.sources(),
                            pending.snapshot(entry.selected.message(), ROUTER_QUEUE));
                    ready.removeFirst();
                    return Optional.of(entry.inFlight);
                }
                if (remaining <= 0) {
                    return Optional.empty();
                }
                remaining = pending.selectionChanged().awaitNanos(remaining);
            }
        } finally {
            pending.selectionLock().unlock();
        }
    }

    @Override
    public void release(Selected<StandardMessage> selected) {
        Objects.requireNonNull(selected, "selected");
        pending.measured("selected_release", () -> {
            requireReady();
            Entry entry = active.get(selected.id());
            if (entry != null && entry.lastReturned == selected) {
                return null;
            }
            if (entry == null || entry.inFlight != selected || !entry.selected.sources().equals(selected.sources())) {
                throw invalid("notCurrentTake");
            }
            // Runtime retries never overwrite the committed snapshot used after process replacement.
            entry.selected = new Selected<>(selected.id(), selected.sources(), pending.snapshot(selected.message(), ROUTER_QUEUE));
            entry.lastReturned = selected;
            entry.inFlight = null;
            ready.addLast(entry);
            pending.selectionChanged().signalAll();
            return null;
        });
    }

    @Override
    public void markRouted(ExecutionId selection) {
        Objects.requireNonNull(selection, "selection");
        pending.measured("selected_mark_routed", () -> {
            requireReady();
            Entry entry = active.get(selection);
            if (entry == null) {
                boolean claimed = pending.database.transaction(ROUTER_QUEUE, "selectedRouting", connection -> {
                    try (var statement = connection.prepareStatement("""
                            SELECT 1 FROM sendium.message_execution
                            WHERE execution_id = ? AND status = 'SELECTED' AND claim_owner = ?
                            """)) {
                        statement.setObject(1, selection.value());
                        statement.setObject(2, claimOwner);
                        try (var row = statement.executeQuery()) {
                            return row.next();
                        }
                    }
                });
                if (claimed) {
                    return null;
                }
                throw invalid("notTaken");
            }
            if (entry.inFlight == null) {
                throw invalid("notTaken");
            }
            active.remove(selection);
            pending.selectionChanged().signalAll();
            return null;
        });
    }

    @Override
    public void complete(ExecutionId selection) {
        Objects.requireNonNull(selection, "selection");
        pending.measured("selected_complete", () -> {
            requireReady();
            pending.database.transaction(ROUTER_QUEUE, "selectedCompletion", connection -> {
                completeStored(connection, selection);
                return null;
            });
            completeRuntime(selection);
            return null;
        });
    }

    boolean sharesPending(PostgresqlPendingMessageStore owner) {
        return pending == owner;
    }

    void completeStored(Connection connection, ExecutionId selection) throws SQLException {
        requireReady();
        try (var statement = connection.prepareStatement(
                "SELECT 1 FROM sendium.message_execution WHERE execution_id = ? AND status <> 'SOURCES_REMOVED'")) {
            statement.setObject(1, selection.value());
            try (var row = statement.executeQuery()) {
                if (row.next()) {
                    throw invalid("completePendingSourcesFirst");
                }
            }
        }
        try (var statement = connection.prepareStatement("""
                UPDATE sendium.message_execution SET selected_snapshot = NULL
                WHERE execution_id = ? AND status = 'SOURCES_REMOVED'
                """)) {
            statement.setObject(1, selection.value());
            statement.executeUpdate();
        }
    }

    void completeRuntime(ExecutionId selection) {
        Entry removed = active.remove(selection);
        ready.remove(removed);
        pending.selectionChanged().signalAll();
    }

    private void refill() {
        int space = capacity - active.size();
        if (space <= 0) {
            return;
        }
        List<Selected<StandardMessage>> recovered;
        try {
            recovered = pending.database.transaction(ROUTER_QUEUE, "selectedRefill", connection -> {
                var batch = new ArrayList<Selected<StandardMessage>>();
                try (var statement = connection.prepareStatement("""
                        SELECT execution_id, selected_snapshot, priority FROM sendium.message_execution
                        WHERE status = 'SELECTED' AND claim_owner IS NULL
                        ORDER BY priority DESC, sequence LIMIT ? FOR UPDATE
                        """)) {
                    statement.setInt(1, space);
                    try (var rows = statement.executeQuery()) {
                        while (rows.next()) {
                            var id = rows.getObject("execution_id", UUID.class);
                            var sources = PostgresqlPendingMessageStore.executionSources(connection, id);
                            var message = codec.decode(rows.getBytes("selected_snapshot"), sources);
                            if (message.priority != rows.getInt("priority")) {
                                throw corrupt("inconsistentSnapshotPriority");
                            }
                            batch.add(new Selected<>(new ExecutionId(id), sources, message));
                        }
                    }
                }
                for (var selected : batch) {
                    try (var statement = connection.prepareStatement(
                            "UPDATE sendium.message_execution SET claim_owner = ? WHERE execution_id = ?")) {
                        statement.setObject(1, claimOwner);
                        statement.setObject(2, selected.id().value());
                        statement.executeUpdate();
                    }
                }
                return List.copyOf(batch);
            });
        } catch (OutboundStorageException failure) {
            if (failure.reason() == UNSUPPORTED) {
                // This is persisted input, not a rejected caller projection. Rollback has finished;
                // fail the physical owner so no ingress continues against an unreadable checkpoint.
                pending.database.failClosed(failure);
            }
            throw failure;
        }
        install(recovered);
    }

    private void install(List<Selected<StandardMessage>> selected) {
        for (var item : selected) {
            var entry = new Entry(item);
            if (active.putIfAbsent(item.id(), entry) != null) {
                throw pending.database.fail(ROUTER_QUEUE, "selectedPublication", corrupt("duplicateRuntimeSelection"));
            }
            ready.addLast(entry);
        }
    }

    static void validateSnapshots(Connection connection) throws SQLException {
        var codec = new PostgresqlSelectedSnapshotCodec();
        try (var statement = connection.prepareStatement("""
                SELECT execution_id, selected_snapshot, priority, status, cleanup_sources FROM sendium.message_execution
                WHERE selected_snapshot IS NOT NULL
                """)) {
            statement.setFetchSize(100);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var sources = PostgresqlRoutedWorkStore.sources(connection, rows,
                            new ExecutionId(rows.getObject("execution_id", UUID.class)));
                    var message = codec.decode(rows.getBytes("selected_snapshot"), sources);
                    if (message.priority != rows.getInt("priority")) {
                        throw corrupt("inconsistentSnapshotPriority");
                    }
                }
            }
        }
    }

    @Override
    public void close() {
        pending.measured("selected_close", () -> {
            state = State.CLOSED;
            active.clear();
            ready.clear();
            pending.selectionChanged().signalAll();
            return null;
        });
    }

    private void requireReady() {
        if (state != State.READY) {
            throw new OutboundStorageException(ROUTER_QUEUE, UNAVAILABLE, "selectedLifecycle|error|reason:notReady");
        }
        pending.requireReady(ROUTER_QUEUE);
    }

    private static OutboundStorageException invalid(String reason) {
        return new OutboundStorageException(ROUTER_QUEUE, INVALID_TRANSITION, "selectedTransition|error|reason:" + reason);
    }

    private static OutboundStorageException corrupt(String reason) {
        return new OutboundStorageException(ROUTER_QUEUE, UNAVAILABLE, "selectedRecovery|error|reason:" + reason);
    }

    private static final class Entry {
        private Selected<StandardMessage> selected;
        private Selected<StandardMessage> inFlight;
        private Selected<StandardMessage> lastReturned;

        private Entry(Selected<StandardMessage> selected) {
            this.selected = selected;
        }
    }
}
