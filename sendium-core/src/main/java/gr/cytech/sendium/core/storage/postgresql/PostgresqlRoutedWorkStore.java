package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.Assignment;
import gr.cytech.sendium.core.outbound.OutboundWork.Completed;
import gr.cytech.sendium.core.outbound.OutboundWork.Routed;
import gr.cytech.sendium.core.outbound.OutboundWork.SelectionId;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.outbound.OutboundWork.WorkId;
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
    static final String CANDIDATES_SQL = """
            SELECT work_id, selection_id, destination, routed_snapshot, sequence,
                selected_snapshot IS NOT NULL AS selected_retained
            FROM sendium.message_execution WHERE status = 'DESTINATION_ASSIGNED' AND claim_owner IS NULL
                AND destination = ? AND sequence > ? ORDER BY sequence LIMIT ? FOR UPDATE
            """;
    private final PostgresqlPendingMessageStore pending;
    private final int capacity;
    private final int prefetch;
    private final UUID claimOwner = UUID.randomUUID();
    private final PostgresqlSelectedSnapshotCodec codec = new PostgresqlSelectedSnapshotCodec(ROUTED_WORK);
    private final Map<WorkId, Entry> active = new HashMap<>();
    private final Map<String, ArrayDeque<Entry>> ready = new HashMap<>();
    private final Map<String, Long> cursors = new HashMap<>();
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
                            "SELECT count(*) FROM sendium.message_execution WHERE work_id IS NOT NULL");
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
                var found = findSelection(connection, assignment.selection());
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
                var work = new WorkId(UUID.randomUUID());
                try (var statement = connection.prepareStatement("""
                        UPDATE sendium.message_execution
                        SET status = 'DESTINATION_ASSIGNED', work_id = ?, destination = ?, routed_snapshot = ?, claim_owner = NULL
                        WHERE selection_id = ? AND status IN ('ACCEPTED', 'SELECTED')
                        """)) {
                    statement.setObject(1, work.value());
                    statement.setString(2, assignment.destination().name());
                    statement.setBytes(3, snapshot);
                    statement.setObject(4, assignment.selection().value());
                    if (statement.executeUpdate() != 1) {
                        throw invalid("invalidExecution");
                    }
                }
                inserted[0] = true;
                return new Routed<>(work, assignment.selection(), assignment.destination().name(),
                        codec.decode(snapshot, assignment.sources()));
            });
            if (inserted[0]) {
                retained++;
            }
            pending.selectionChanged().signalAll();
            return result;
        });
    }

    /** Direct store callers may supply their own SelectionId; consume only complete, unselected ownership. */
    private void bindExecution(Connection connection, Assignment<StandardMessage> assignment) throws SQLException {
        Set<SourceId> owned = PostgresqlPendingMessageStore.executionSources(connection, assignment.selection().value());
        if (!owned.isEmpty()) {
            if (!owned.equals(assignment.sources())) {
                throw invalid("conflictingSources");
            }
            return;
        }
        var owners = new HashSet<UUID>();
        for (SourceId source : assignment.sources()) {
            try (var statement = connection.prepareStatement("""
                    SELECT e.selection_id, e.status FROM sendium.message_execution e
                    JOIN sendium.message_execution_source m USING (selection_id) WHERE m.source_id = ?
                    """)) {
                statement.setObject(1, source.value());
                try (var row = statement.executeQuery()) {
                    if (!row.next() || !"ACCEPTED".equals(row.getString("status"))) {
                        throw invalid("invalidSourceOwnership");
                    }
                    owners.add(row.getObject("selection_id", UUID.class));
                }
            }
        }
        for (UUID owner : owners) {
            if (!assignment.sources().containsAll(PostgresqlPendingMessageStore.executionSources(connection, owner))) {
                throw invalid("partialExecutionSources");
            }
            // Multipart recipes cannot be arbitrarily regrouped; normal selection already uses its allocated key.
            try (var statement = connection.prepareStatement("""
                    DELETE FROM sendium.message_execution WHERE selection_id = ? AND status = 'ACCEPTED' AND original_sources IS NULL
                    """)) {
                statement.setObject(1, owner);
                if (statement.executeUpdate() != 1) {
                    throw invalid("invalidSourceOwnership");
                }
            }
        }
        try (var statement = connection.prepareStatement("""
                INSERT INTO sendium.message_execution (selection_id, priority, eligible_at) VALUES (?, ?, '-infinity')
                """)) {
            statement.setObject(1, assignment.selection().value());
            statement.setInt(2, assignment.destination().message().priority);
            statement.executeUpdate();
        }
        for (SourceId source : assignment.sources()) {
            try (var statement = connection.prepareStatement(
                    "INSERT INTO sendium.message_execution_source (selection_id, source_id) VALUES (?, ?)")) {
                statement.setObject(1, assignment.selection().value());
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
            pending.database.transaction(ROUTED_WORK, "routedDeferral", connection -> {
                try (var statement = connection.prepareStatement("""
                        UPDATE sendium.message_execution SET claim_owner = NULL
                        WHERE work_id = ? AND status = 'DESTINATION_ASSIGNED' AND claim_owner = ?
                        """)) {
                    statement.setObject(1, taken.id().value());
                    statement.setObject(2, claimOwner);
                    if (statement.executeUpdate() != 1) {
                        throw invalid("notClaimed");
                    }
                }
                return null;
            });
            active.remove(taken.id());
            pending.selectionChanged().signalAll();
            return null;
        });
    }

    @Override
    public Completed complete(WorkId id) {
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
                            UPDATE sendium.message_execution SET status = 'OUTBOUND_COMPLETE', claim_owner = NULL WHERE work_id = ?
                            """)) {
                        statement.setObject(1, id.value());
                        statement.executeUpdate();
                    }
                }
                return new Completed(found.work.selection(), found.sources);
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
    public Completed completeAndForget(WorkId id, SelectionId selection, Set<SourceId> sources,
                                      PostgresqlPendingMessageStore owner, PostgresqlSelectedRouterStore selected) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(selection, "selection");
        Set<SourceId> expectedSources = Set.copyOf(sources);
        if (pending != owner || !selected.sharesPending(pending)) {
            throw invalid("unsharedPendingOwner");
        }
        return pending.measured("routed_complete", () -> {
            requireReady();
            var result = pending.database.transaction(ROUTED_WORK, "outboundCompletion", connection -> {
                var found = findWork(connection, id);
                if (found == null || !found.work.selection().equals(selection) || !found.sources.equals(expectedSources)) {
                    throw invalid("conflictingCompletionOwnership");
                }
                if ("DESTINATION_ASSIGNED".equals(found.status)) {
                    Entry entry = active.get(id);
                    if (entry == null || entry.inFlight == null) {
                        throw invalid("notTaken");
                    }
                    try (var statement = connection.prepareStatement("""
                            UPDATE sendium.message_execution SET status = 'OUTBOUND_COMPLETE', claim_owner = NULL WHERE work_id = ?
                            """)) {
                        statement.setObject(1, id.value());
                        statement.executeUpdate();
                    }
                }
                int removed = pending.completeSources(connection, expectedSources);
                selected.completeStored(connection, selection);
                try (var statement = connection.prepareStatement("""
                        DELETE FROM sendium.message_execution
                        WHERE selection_id = ? AND status = 'SOURCES_REMOVED' AND selected_snapshot IS NULL
                        """)) {
                    statement.setObject(1, selection.value());
                    if (statement.executeUpdate() != 1) {
                        throw invalid("completeEarlierSourcesFirst");
                    }
                }
                return new AtomicCompletion(new Completed(selection, expectedSources), removed);
            });
            pending.sourcesCompleted(result.removedSources());
            selected.completeRuntime(selection);
            active.remove(id);
            retained--;
            pending.selectionChanged().signalAll();
            return result.completed();
        });
    }

    public List<WorkId> terminalWorkAfter(WorkId afterExclusive, int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("routedRecovery|error|reason:nonPositivePageLimit");
        }
        return pending.measured("routed_terminal", () -> {
            requireReady();
            return pending.database.transaction(ROUTED_WORK, "routedRecovery", connection -> {
                String cursor = afterExclusive == null ? "" : " AND (work_msb, work_lsb) > (?, ?)";
                try (var statement = connection.prepareStatement("""
                        SELECT work_id FROM sendium.message_execution WHERE status IN ('OUTBOUND_COMPLETE', 'SOURCES_REMOVED')
                        """ + cursor + " ORDER BY work_msb, work_lsb LIMIT ?")) {
                    int index = 1;
                    if (afterExclusive != null) {
                        statement.setLong(index++, afterExclusive.value().getMostSignificantBits());
                        statement.setLong(index++, afterExclusive.value().getLeastSignificantBits());
                    }
                    statement.setInt(index, limit);
                    var ids = new ArrayList<WorkId>();
                    try (var rows = statement.executeQuery()) {
                        while (rows.next()) {
                            ids.add(new WorkId(rows.getObject(1, UUID.class)));
                        }
                    }
                    return List.copyOf(ids);
                }
            });
        });
    }

    public Set<SourceId> sourcesFor(WorkId id) {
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
    public void forget(SelectionId selection) {
        Objects.requireNonNull(selection, "selection");
        pending.measured("routed_forget", () -> {
            requireReady();
            int removed = pending.database.transaction(ROUTED_WORK, "routedForget", connection -> {
                var found = findSelection(connection, selection);
                if (found == null) {
                    return 0;
                }
                if (!"SOURCES_REMOVED".equals(found.status) || found.selectedRetained) {
                    throw invalid("completeEarlierSourcesFirst");
                }
                try (var statement = connection.prepareStatement(
                        "DELETE FROM sendium.message_execution WHERE selection_id = ? AND status = 'SOURCES_REMOVED'")) {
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
        List<Stored> batch;
        try {
            batch = pending.database.transaction(ROUTED_WORK, "routedRefill", connection -> {
                var candidates = candidates(connection, destination, cursors.getOrDefault(destination, 0L), space);
                if (candidates.isEmpty() && cursors.containsKey(destination)) {
                    candidates = candidates(connection, destination, 0L, space);
                }
                if (candidates.isEmpty()) {
                    return candidates;
                }
                try (var statement = connection.prepareStatement("""
                        UPDATE sendium.message_execution SET claim_owner = ?
                        WHERE work_id = ? AND status = 'DESTINATION_ASSIGNED' AND claim_owner IS NULL
                        """)) {
                    for (Stored item : candidates) {
                        statement.setObject(1, claimOwner);
                        statement.setObject(2, item.work.id().value());
                        statement.addBatch();
                    }
                    int[] counts = statement.executeBatch();
                    if (counts.length != candidates.size() ||
                            Arrays.stream(counts).anyMatch(count -> count != 1 && count != Statement.SUCCESS_NO_INFO)) {
                        throw new OutboundStorageException(ROUTED_WORK, UNAVAILABLE, "routedRefill|error|reason:incompleteClaims");
                    }
                }
                return candidates;
            });
        } catch (OutboundStorageException failure) {
            if (failure.reason() == UNSUPPORTED) {
                pending.database.failClosed(failure);
            }
            throw failure;
        }
        if (batch.isEmpty()) {
            cursors.remove(destination);
        }
        for (Stored item : batch) {
            var entry = new Entry(item.work);
            if (active.putIfAbsent(item.work.id(), entry) != null) {
                throw pending.database.fail(ROUTED_WORK, "routedRefill", invalid("duplicateRuntimeWork"));
            }
            ready.computeIfAbsent(destination, ignored -> new ArrayDeque<>()).addLast(entry);
            cursors.put(destination, item.sequence);
        }
    }

    private List<Stored> candidates(Connection connection, String destination, long after, int limit) throws SQLException {
        var snapshots = new ArrayList<StoredEnvelope>();
        try (var statement = connection.prepareStatement(CANDIDATES_SQL)) {
            statement.setString(1, destination);
            statement.setLong(2, after);
            statement.setInt(3, limit);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    snapshots.add(new StoredEnvelope(new WorkId(rows.getObject("work_id", UUID.class)),
                            new SelectionId(rows.getObject("selection_id", UUID.class)), rows.getString("destination"),
                            rows.getBytes("routed_snapshot"), rows.getLong("sequence"), rows.getBoolean("selected_retained")));
                }
            }
        }
        if (snapshots.isEmpty()) {
            return List.of();
        }
        var sources = PostgresqlPendingMessageStore.executionSources(connection,
                snapshots.stream().map(item -> item.selection().value()).toList());
        var batch = new ArrayList<Stored>();
        for (var item : snapshots) {
            var owned = Set.copyOf(sources.getOrDefault(item.selection().value(), Set.of()));
            var work = new Routed<>(item.work(), item.selection(), item.destination(), codec.decode(item.snapshot(), owned));
            batch.add(new Stored(work, owned, "DESTINATION_ASSIGNED", item.sequence(), item.selectedRetained()));
        }
        return List.copyOf(batch);
    }

    private Stored findSelection(Connection connection, SelectionId id) throws SQLException {
        return find(connection, "selection_id", id.value());
    }

    private Stored findWork(Connection connection, WorkId id) throws SQLException {
        return find(connection, "work_id", id.value());
    }

    private Stored find(Connection connection, String column, UUID id) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT * FROM sendium.message_execution WHERE " + column + " = ? AND work_id IS NOT NULL")) {
            statement.setObject(1, id);
            try (var row = statement.executeQuery()) {
                return row.next() ? read(connection, row) : null;
            }
        }
    }

    private Stored read(Connection connection, ResultSet row) throws SQLException {
        var selection = new SelectionId(row.getObject("selection_id", UUID.class));
        String status = row.getString("status");
        var sources = sources(connection, row, selection);
        var message = codec.decode(row.getBytes("routed_snapshot"), sources);
        return new Stored(new Routed<>(new WorkId(row.getObject("work_id", UUID.class)), selection,
                row.getString("destination"), message), sources, status, row.getLong("sequence"),
                row.getBytes("selected_snapshot") != null);
    }

    static Set<SourceId> sources(Connection connection, ResultSet row, SelectionId selection) throws SQLException {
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
                "SELECT * FROM sendium.message_execution WHERE work_id IS NOT NULL")) {
            statement.setFetchSize(100);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var sources = sources(connection, rows, new SelectionId(rows.getObject("selection_id", UUID.class)));
                    codec.decode(rows.getBytes("routed_snapshot"), sources);
                    if ("SOURCES_REMOVED".equals(rows.getString("status"))) {
                        validateCleanupSources(connection, rows.getObject("selection_id", UUID.class), sources);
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
                WHERE status = 'SOURCES_REMOVED' AND selection_id <> ? AND cleanup_sources && ?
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
        return new Routed<>(work.id(), work.selection(), work.destination(), pending.snapshot(message, ROUTED_WORK));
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
            cursors.clear();
            pending.selectionChanged().signalAll();
            return null;
        });
    }

    private record Stored(Routed<StandardMessage> work, Set<SourceId> sources, String status, long sequence, boolean selectedRetained) { }

    private record StoredEnvelope(WorkId work, SelectionId selection, String destination, byte[] snapshot,
                                  long sequence, boolean selectedRetained) { }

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
