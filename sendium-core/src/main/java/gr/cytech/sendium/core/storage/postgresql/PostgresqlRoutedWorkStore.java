package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.Assignment;
import gr.cytech.sendium.core.outbound.OutboundWork.Completed;
import gr.cytech.sendium.core.outbound.OutboundWork.ExecutionId;
import gr.cytech.sendium.core.outbound.OutboundWork.Routed;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import gr.cytech.sendium.core.storage.RoutedWorkStore;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static gr.cytech.sendium.core.storage.OutboundStage.Role.ROUTED_WORK;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.CAPACITY_EXCEEDED;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.INVALID_TRANSITION;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNSUPPORTED;

/** One committed assignment per execution, sharing the pending owner's physical JDBC session. */
public final class PostgresqlRoutedWorkStore implements RoutedWorkStore<StandardMessage> {
    // Both queries pin claim_owner to one value. Listing it in the order also lets
    // PostgreSQL use the index order directly for the IS NULL case.
    private static final String CANDIDATES = """
            SELECT execution_id, destination, routed_snapshot
            FROM sendium.message_execution WHERE status = 'DESTINATION_ASSIGNED' AND destination = ? AND %s
            ORDER BY claim_owner, priority DESC, sequence LIMIT ? FOR UPDATE
            """;
    static final String CANDIDATES_SQL = CANDIDATES.formatted("claim_owner IS NULL");
    private static final String DEFERRED_SQL = CANDIDATES.formatted("claim_owner = ?");
    private final PostgresqlPendingMessageStore pending;
    private final int capacity;
    private final int prefetch;
    private final UUID claimOwner = UUID.randomUUID();
    private final UUID firstDeferredOwner = UUID.randomUUID();
    private final UUID secondDeferredOwner = UUID.randomUUID();
    private final PostgresqlSelectedSnapshotCodec codec = new PostgresqlSelectedSnapshotCodec(ROUTED_WORK);
    private final Map<ExecutionId, Entry> active = new HashMap<>();
    private final Map<String, ArrayDeque<Entry>> ready = new HashMap<>();
    private final Map<String, UUID> deferringTo = new HashMap<>();
    private long retained;
    private State state = State.NEW;

    public PostgresqlRoutedWorkStore(PostgresqlPendingMessageStore pending, int capacity) {
        this(pending, capacity, 1);
    }

    public PostgresqlRoutedWorkStore(PostgresqlPendingMessageStore pending, int capacity, int prefetch) {
        this.pending = Objects.requireNonNull(pending, "pending");
        if (capacity <= 0 || prefetch <= 0) {
            throw new IllegalArgumentException("routedConfiguration|error|reason:nonPositiveCapacity");
        }
        this.capacity = capacity;
        this.prefetch = prefetch;
    }

    @Override
    public void open() {
        pending.measured("routed_open", () -> {
            if (state == State.READY) {
                requireReady();
                return null;
            }
            if (state != State.NEW) {
                throw invalid("cannotReopen");
            }
            try {
                pending.attachRouted(this);
                retained = pending.database.transaction(ROUTED_WORK, "routedRecovery", connection -> {
                    try (var statement = connection.prepareStatement(
                            "SELECT count(*) FROM sendium.message_execution WHERE routed_snapshot IS NOT NULL");
                         var row = statement.executeQuery()) {
                        row.next();
                        return row.getLong(1);
                    }
                });
                state = State.READY;
            } catch (RuntimeException | Error failure) {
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
            return new Status("postgresql", true,
                    state == State.READY && pending.status().state() != State.READY ? State.FAILED : state);
        } finally {
            pending.selectionLock().unlock();
        }
    }

    @Override
    public Routed<StandardMessage> record(Assignment<StandardMessage> assignment) {
        Objects.requireNonNull(assignment, "assignment");
        return pending.measured("routed_record", () -> {
            requireReady();
            boolean[] inserted = {false};
            var result = pending.database.transaction(ROUTED_WORK, "routedPublication", connection -> {
                var found = findWork(connection, assignment.id());
                if (found != null) {
                    if (!found.sources.equals(assignment.sources()) ||
                            !found.work.destination().equals(assignment.destination().name())) {
                        throw invalid("conflictingAssignment");
                    }
                    return found.work;
                }
                if (retained >= capacity) {
                    throw new OutboundStorageException(ROUTED_WORK, CAPACITY_EXCEEDED, "routedAdmission|error|reason:capacityReached");
                }
                byte[] snapshot = codec.encode(assignment.destination().message(), assignment.sources());
                bindExecution(connection, assignment);
                try (var statement = connection.prepareStatement("""
                        UPDATE sendium.message_execution
                        SET status = 'DESTINATION_ASSIGNED', destination = ?, routed_snapshot = ?, claim_owner = NULL
                        WHERE execution_id = ? AND status IN ('ACCEPTED', 'SELECTED')
                        """)) {
                    statement.setString(1, assignment.destination().name());
                    statement.setBytes(2, snapshot);
                    statement.setObject(3, assignment.id().value());
                    if (statement.executeUpdate() != 1) {
                        throw invalid("invalidExecution");
                    }
                }
                inserted[0] = true;
                return new Routed<>(assignment.id(), assignment.destination().name(),
                        codec.decode(snapshot, assignment.sources()));
            });
            if (inserted[0]) {
                retained++;
            }
            pending.selectionChanged().signalAll();
            return result;
        });
    }

    /** Direct store callers may supply their own ExecutionId; consume only complete, unselected ownership. */
    private void bindExecution(Connection connection, Assignment<StandardMessage> assignment) throws SQLException {
        Set<SourceId> owned = PostgresqlPendingMessageStore.executionSources(connection, assignment.id().value());
        if (!owned.isEmpty()) {
            if (!owned.equals(assignment.sources())) {
                throw invalid("conflictingSources");
            }
            return;
        }
        var owners = new HashSet<UUID>();
        for (SourceId source : assignment.sources()) {
            try (var statement = connection.prepareStatement("""
                    SELECT e.execution_id, e.status FROM sendium.message_execution e
                    JOIN sendium.message_execution_source m USING (execution_id) WHERE m.source_id = ?
                    """)) {
                statement.setObject(1, source.value());
                try (var row = statement.executeQuery()) {
                    if (!row.next() || !"ACCEPTED".equals(row.getString("status"))) {
                        throw invalid("invalidSourceOwnership");
                    }
                    owners.add(row.getObject("execution_id", UUID.class));
                }
            }
        }
        for (UUID owner : owners) {
            if (!assignment.sources().containsAll(PostgresqlPendingMessageStore.executionSources(connection, owner))) {
                throw invalid("partialExecutionSources");
            }
            // Multipart recipes cannot be arbitrarily regrouped; normal selection already uses its allocated key.
            try (var statement = connection.prepareStatement("""
                    DELETE FROM sendium.message_execution WHERE execution_id = ? AND status = 'ACCEPTED' AND original_sources IS NULL
                    """)) {
                statement.setObject(1, owner);
                if (statement.executeUpdate() != 1) {
                    throw invalid("invalidSourceOwnership");
                }
            }
        }
        try (var statement = connection.prepareStatement("""
                INSERT INTO sendium.message_execution (execution_id, priority, eligible_at) VALUES (?, ?, '-infinity')
                """)) {
            statement.setObject(1, assignment.id().value());
            statement.setInt(2, assignment.destination().message().priority);
            statement.executeUpdate();
        }
        for (SourceId source : assignment.sources()) {
            try (var statement = connection.prepareStatement(
                    "INSERT INTO sendium.message_execution_source (execution_id, source_id) VALUES (?, ?)")) {
                statement.setObject(1, assignment.id().value());
                statement.setObject(2, source.value());
                statement.executeUpdate();
            }
        }
    }

    @Override
    public Optional<Routed<StandardMessage>> take(String destination, Duration timeout) throws InterruptedException {
        Objects.requireNonNull(destination, "destination");
        Objects.requireNonNull(timeout, "timeout");
        if (destination.isBlank() || timeout.isNegative()) {
            throw new IllegalArgumentException("routedTake|error|reason:invalidArgument");
        }
        long started = System.nanoTime();
        Throwable outcome = null;
        try {
            return takeWork(destination, timeout);
        } catch (InterruptedException | RuntimeException | Error failure) {
            outcome = failure;
            throw failure;
        } finally {
            pending.recordOperation("routed_take", started, outcome == null ? "success" : "error",
                    outcome == null ? "NONE" : outcome instanceof OutboundStorageException storage ? storage.reason().name() : "OTHER");
        }
    }

    private Optional<Routed<StandardMessage>> takeWork(String destination, Duration timeout) throws InterruptedException {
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
                var queue = ready.get(destination);
                if (queue == null || queue.isEmpty()) {
                    refill(destination);
                    queue = ready.get(destination);
                }
                if (queue != null && !queue.isEmpty()) {
                    Entry entry = queue.peekFirst();
                    entry.inFlight = projection(entry.work, entry.message);
                    queue.removeFirst();
                    if (queue.isEmpty()) {
                        ready.remove(destination);
                    }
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
    public void release(Routed<StandardMessage> taken) {
        Objects.requireNonNull(taken, "taken");
        pending.measured("routed_release", () -> {
            requireReady();
            Entry entry = active.get(taken.id());
            if (entry != null && entry.lastReturned == taken) {
                return null;
            }
            entry = current(taken);
            entry.message = pending.snapshot(taken.message(), ROUTED_WORK);
            entry.inFlight = null;
            entry.lastReturned = taken;
            ready.computeIfAbsent(taken.destination(), ignored -> new ArrayDeque<>()).addLast(entry);
            pending.selectionChanged().signalAll();
            return null;
        });
    }

    @Override
    public void defer(Routed<StandardMessage> taken) {
        Objects.requireNonNull(taken, "taken");
        pending.measured("routed_defer", () -> {
            requireReady();
            current(taken);
            UUID deferredOwner = deferringTo.getOrDefault(taken.destination(), firstDeferredOwner);
            pending.database.transaction(ROUTED_WORK, "routedDeferral", connection -> {
                try (var statement = connection.prepareStatement("""
                        UPDATE sendium.message_execution SET claim_owner = ?
                        WHERE execution_id = ? AND status = 'DESTINATION_ASSIGNED' AND claim_owner = ?
                        """)) {
                    statement.setObject(1, deferredOwner);
                    statement.setObject(2, taken.id().value());
                    statement.setObject(3, claimOwner);
                    if (statement.executeUpdate() != 1) {
                        throw invalid("notClaimed");
                    }
                }
                return null;
            });
            deferringTo.put(taken.destination(), deferredOwner);
            active.remove(taken.id());
            pending.selectionChanged().signalAll();
            return null;
        });
    }

    @Override
    public Completed complete(ExecutionId id) {
        Objects.requireNonNull(id, "id");
        return pending.measured("routed_complete", () -> {
            requireReady();
            Completed result = pending.database.transaction(ROUTED_WORK, "routedCompletion", connection -> {
                var found = findWork(connection, id);
                if (found == null) {
                    throw invalid("unknownWork");
                }
                if ("DESTINATION_ASSIGNED".equals(found.status)) {
                    Entry entry = active.get(id);
                    if (entry == null || entry.inFlight == null) {
                        throw invalid("notTaken");
                    }
                    try (var statement = connection.prepareStatement("""
                            UPDATE sendium.message_execution SET status = 'OUTBOUND_COMPLETE', claim_owner = NULL WHERE execution_id = ?
                            """)) {
                        statement.setObject(1, id.value());
                        statement.executeUpdate();
                    }
                }
                return new Completed(found.work.id(), found.sources);
            });
            active.remove(id);
            pending.selectionChanged().signalAll();
            return result;
        });
    }

    /**
     * Completes co-located ownership after the coordinator has authorized terminal handoffs.
     * SQL and runtime counters remain store-owned; no memory state is retired before commit.
     */
    public Completed completeAndForget(ExecutionId id, Set<SourceId> sources,
                                      PostgresqlPendingMessageStore owner, PostgresqlSelectedRouterStore selected) {
        Objects.requireNonNull(id, "id");
        Set<SourceId> expectedSources = Set.copyOf(sources);
        if (pending != owner || !selected.sharesPending(pending)) {
            throw invalid("unsharedPendingOwner");
        }
        return pending.measured("routed_complete", () -> {
            requireReady();
            var result = pending.database.transaction(ROUTED_WORK, "outboundCompletion", connection -> {
                var found = findWork(connection, id);
                if (found == null || !found.sources.equals(expectedSources)) {
                    throw invalid("conflictingCompletionOwnership");
                }
                if ("DESTINATION_ASSIGNED".equals(found.status)) {
                    Entry entry = active.get(id);
                    if (entry == null || entry.inFlight == null) {
                        throw invalid("notTaken");
                    }
                    try (var statement = connection.prepareStatement("""
                            UPDATE sendium.message_execution SET status = 'OUTBOUND_COMPLETE', claim_owner = NULL WHERE execution_id = ?
                            """)) {
                        statement.setObject(1, id.value());
                        statement.executeUpdate();
                    }
                }
                int removed = pending.completeSources(connection, expectedSources);
                selected.completeStored(connection, id);
                try (var statement = connection.prepareStatement("""
                        DELETE FROM sendium.message_execution
                        WHERE execution_id = ? AND status = 'SOURCES_REMOVED' AND selected_snapshot IS NULL
                        """)) {
                    statement.setObject(1, id.value());
                    if (statement.executeUpdate() != 1) {
                        throw invalid("completeEarlierSourcesFirst");
                    }
                }
                return new AtomicCompletion(new Completed(id, expectedSources), removed);
            });
            pending.sourcesCompleted(result.removedSources());
            selected.completeRuntime(id);
            active.remove(id);
            retained--;
            pending.selectionChanged().signalAll();
            return result.completed();
        });
    }

    public List<ExecutionId> terminalWorkAfter(ExecutionId afterExclusive, int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("routedRecovery|error|reason:nonPositivePageLimit");
        }
        return pending.measured("routed_terminal", () -> {
            requireReady();
            return pending.database.transaction(ROUTED_WORK, "routedRecovery", connection -> {
                String cursor = afterExclusive == null ? "" : " AND execution_id > ?";
                try (var statement = connection.prepareStatement("""
                        SELECT execution_id FROM sendium.message_execution WHERE status IN ('OUTBOUND_COMPLETE', 'SOURCES_REMOVED')
                        """ + cursor + " ORDER BY execution_id LIMIT ?")) {
                    int index = 1;
                    if (afterExclusive != null) {
                        statement.setObject(index++, afterExclusive.value());
                    }
                    statement.setInt(index, limit);
                    var ids = new ArrayList<ExecutionId>();
                    try (var rows = statement.executeQuery()) {
                        while (rows.next()) {
                            ids.add(new ExecutionId(rows.getObject(1, UUID.class)));
                        }
                    }
                    return List.copyOf(ids);
                }
            });
        });
    }

    public Set<SourceId> sourcesFor(ExecutionId id) {
        Objects.requireNonNull(id, "id");
        return pending.measured("routed_sources", () -> {
            requireReady();
            return pending.database.transaction(ROUTED_WORK, "routedOwnership", connection -> {
                var found = findWork(connection, id);
                if (found == null) {
                    throw invalid("unknownWork");
                }
                return found.sources;
            });
        });
    }

    @Override
    public void forget(ExecutionId selection) {
        Objects.requireNonNull(selection, "selection");
        pending.measured("routed_forget", () -> {
            requireReady();
            int removed = pending.database.transaction(ROUTED_WORK, "routedForget", connection -> {
                var found = findWork(connection, selection);
                if (found == null) {
                    return 0;
                }
                if (!"SOURCES_REMOVED".equals(found.status) || found.selectedRetained) {
                    throw invalid("completeEarlierSourcesFirst");
                }
                try (var statement = connection.prepareStatement(
                        "DELETE FROM sendium.message_execution WHERE execution_id = ? AND status = 'SOURCES_REMOVED'")) {
                    statement.setObject(1, selection.value());
                    return statement.executeUpdate();
                }
            });
            retained -= removed;
            pending.selectionChanged().signalAll();
            return null;
        });
    }

    private void refill(String destination) {
        long hydrated = active.values().stream().filter(entry -> entry.work.destination().equals(destination)).count();
        int space = (int) Math.max(0, prefetch - hydrated);
        if (space == 0) {
            return;
        }
        Refill refill;
        try {
            refill = pending.database.transaction(ROUTED_WORK, "routedRefill", connection -> {
                var candidates = claim(connection, destination, space, null);
                UUID deferredOwner = deferringTo.get(destination);
                if (!candidates.isEmpty() || deferredOwner == null) {
                    return new Refill(candidates, deferredOwner);
                }
                // Retry a pass of deferred work only when fresh work is exhausted. Failed retries
                // return to the other pass so a blocked head cannot hide the rest of this pass.
                UUID retryOwner = deferredOwner.equals(firstDeferredOwner) ? secondDeferredOwner : firstDeferredOwner;
                candidates = claim(connection, destination, space, retryOwner);
                if (!candidates.isEmpty()) {
                    return new Refill(candidates, deferredOwner);
                }
                candidates = claim(connection, destination, space, deferredOwner);
                return new Refill(candidates, candidates.isEmpty() ? null : retryOwner);
            });
        } catch (OutboundStorageException failure) {
            if (failure.reason() == UNSUPPORTED) {
                pending.database.failClosed(failure);
            }
            throw failure;
        }
        if (refill.deferredOwner() == null) {
            deferringTo.remove(destination);
        } else {
            deferringTo.put(destination, refill.deferredOwner());
        }
        for (var work : refill.work()) {
            var entry = new Entry(work);
            if (active.putIfAbsent(work.id(), entry) != null) {
                throw pending.database.fail(ROUTED_WORK, "routedRefill", invalid("duplicateRuntimeWork"));
            }
            ready.computeIfAbsent(destination, ignored -> new ArrayDeque<>()).addLast(entry);
        }
    }

    private List<Routed<StandardMessage>> claim(Connection connection, String destination, int limit, UUID previousOwner) throws SQLException {
        var snapshots = new ArrayList<StoredEnvelope>();
        try (var statement = connection.prepareStatement(previousOwner == null ? CANDIDATES_SQL : DEFERRED_SQL)) {
            statement.setString(1, destination);
            int parameter = 2;
            if (previousOwner != null) {
                statement.setObject(parameter++, previousOwner);
            }
            statement.setInt(parameter, limit);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    snapshots.add(new StoredEnvelope(new ExecutionId(rows.getObject("execution_id", UUID.class)), rows.getString("destination"),
                            rows.getBytes("routed_snapshot")));
                }
            }
        }
        if (snapshots.isEmpty()) {
            return List.of();
        }
        var sources = PostgresqlPendingMessageStore.executionSources(connection,
                snapshots.stream().map(item -> item.id().value()).toList());
        var batch = new ArrayList<Routed<StandardMessage>>();
        for (var item : snapshots) {
            var owned = Set.copyOf(sources.getOrDefault(item.id().value(), Set.of()));
            batch.add(new Routed<>(item.id(), item.destination(), codec.decode(item.snapshot(), owned)));
        }
        try (var statement = connection.prepareStatement("""
                UPDATE sendium.message_execution SET claim_owner = ?
                WHERE execution_id = ? AND status = 'DESTINATION_ASSIGNED' AND claim_owner IS NOT DISTINCT FROM ?
                """)) {
            for (var work : batch) {
                statement.setObject(1, claimOwner);
                statement.setObject(2, work.id().value());
                statement.setObject(3, previousOwner);
                statement.addBatch();
            }
            int[] counts = statement.executeBatch();
            if (counts.length != batch.size() ||
                    Arrays.stream(counts).anyMatch(count -> count != 1 && count != Statement.SUCCESS_NO_INFO)) {
                throw new OutboundStorageException(ROUTED_WORK, UNAVAILABLE, "routedRefill|error|reason:incompleteClaims");
            }
        }
        return List.copyOf(batch);
    }

    private Stored findWork(Connection connection, ExecutionId id) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT * FROM sendium.message_execution WHERE execution_id = ? AND routed_snapshot IS NOT NULL
                """)) {
            statement.setObject(1, id.value());
            try (var row = statement.executeQuery()) {
                return row.next() ? read(connection, row) : null;
            }
        }
    }

    private Stored read(Connection connection, ResultSet row) throws SQLException {
        var selection = new ExecutionId(row.getObject("execution_id", UUID.class));
        String status = row.getString("status");
        var sources = sources(connection, row, selection);
        var message = codec.decode(row.getBytes("routed_snapshot"), sources);
        return new Stored(new Routed<>(selection,
                row.getString("destination"), message), sources, status,
                row.getBytes("selected_snapshot") != null);
    }

    static Set<SourceId> sources(Connection connection, ResultSet row, ExecutionId selection) throws SQLException {
        if (!"SOURCES_REMOVED".equals(row.getString("status"))) {
            return PostgresqlPendingMessageStore.executionSources(connection, selection.value());
        }
        var array = row.getArray("cleanup_sources");
        try {
            List<SourceId> sources = Arrays.stream((UUID[]) array.getArray()).map(SourceId::new).toList();
            if (sources.isEmpty() || new HashSet<>(sources).size() != sources.size()) {
                throw new OutboundStorageException(ROUTED_WORK, UNAVAILABLE, "routedRecovery|error|reason:invalidCleanupSources");
            }
            return Set.copyOf(sources);
        } finally {
            array.free();
        }
    }

    static void validateSnapshots(Connection connection) throws SQLException {
        var codec = new PostgresqlSelectedSnapshotCodec(ROUTED_WORK);
        try (var statement = connection.prepareStatement(
                "SELECT * FROM sendium.message_execution WHERE routed_snapshot IS NOT NULL")) {
            statement.setFetchSize(100);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var sources = sources(connection, rows, new ExecutionId(rows.getObject("execution_id", UUID.class)));
                    codec.decode(rows.getBytes("routed_snapshot"), sources);
                    if ("SOURCES_REMOVED".equals(rows.getString("status"))) {
                        validateCleanupSources(connection, rows.getObject("execution_id", UUID.class), sources);
                    }
                }
            }
        }
    }

    private static void validateCleanupSources(Connection connection, UUID selection, Set<SourceId> sources) throws SQLException {
        var ids = connection.createArrayOf("uuid", sources.stream().map(SourceId::value).toArray(UUID[]::new));
        try (var statement = connection.prepareStatement("""
                SELECT 1 FROM sendium.message_source WHERE source_id = ANY (?)
                UNION ALL
                SELECT 1 FROM sendium.message_execution
                WHERE status = 'SOURCES_REMOVED' AND execution_id <> ? AND cleanup_sources && ?
                LIMIT 1
                """)) {
            statement.setArray(1, ids);
            statement.setObject(2, selection);
            statement.setArray(3, ids);
            try (var row = statement.executeQuery()) {
                if (row.next()) {
                    throw new OutboundStorageException(ROUTED_WORK, UNAVAILABLE,
                            "routedRecovery|error|reason:conflictingCleanupSources");
                }
            }
        } finally {
            ids.free();
        }
    }

    private Entry current(Routed<StandardMessage> taken) {
        Entry entry = active.get(taken.id());
        if (entry == null || entry.inFlight != taken) {
            throw invalid("notCurrentTake");
        }
        return entry;
    }

    private Routed<StandardMessage> projection(Routed<StandardMessage> work, StandardMessage message) {
        return new Routed<>(work.id(), work.destination(), pending.snapshot(message, ROUTED_WORK));
    }

    private void requireReady() {
        if (state != State.READY) {
            throw new OutboundStorageException(ROUTED_WORK, UNAVAILABLE, "routedLifecycle|error|reason:notReady");
        }
        pending.requireReady(ROUTED_WORK);
    }

    private static OutboundStorageException invalid(String reason) {
        return new OutboundStorageException(ROUTED_WORK, INVALID_TRANSITION, "routedTransition|error|reason:" + reason);
    }

    @Override
    public void close() {
        pending.measured("routed_close", () -> {
            state = State.CLOSED;
            active.clear();
            ready.clear();
            deferringTo.clear();
            pending.selectionChanged().signalAll();
            return null;
        });
    }

    private record Stored(Routed<StandardMessage> work, Set<SourceId> sources, String status, boolean selectedRetained) { }

    private record StoredEnvelope(ExecutionId id, String destination, byte[] snapshot) { }

    private record Refill(List<Routed<StandardMessage>> work, UUID deferredOwner) { }

    private record AtomicCompletion(Completed completed, int removedSources) { }

    private static final class Entry {
        private final Routed<StandardMessage> work;
        private StandardMessage message;
        private Routed<StandardMessage> inFlight;
        private Routed<StandardMessage> lastReturned;

        private Entry(Routed<StandardMessage> work) {
            this.work = work;
            this.message = work.message();
        }
    }
}
