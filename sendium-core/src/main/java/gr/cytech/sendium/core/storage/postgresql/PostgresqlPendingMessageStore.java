package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.ExecutionId;
import gr.cytech.sendium.core.outbound.OutboundWork.Selected;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import gr.cytech.sendium.core.storage.PendingMessageStore;
import gr.cytech.sendium.core.storage.internal.IndexedMultipartSource;
import gr.cytech.sendium.core.storage.internal.PendingSelectionSource;
import gr.cytech.sendium.core.storage.pending.MultipartMembership;
import gr.cytech.sendium.core.storage.pending.PendingMessageData;
import gr.cytech.sendium.core.storage.pending.PendingRecordCodec;
import gr.cytech.sendium.core.storage.pending.PendingSourceRecord;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static gr.cytech.sendium.core.storage.OutboundStage.Role.PENDING;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.CAPACITY_EXCEEDED;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.INVALID_TRANSITION;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.OWNERSHIP_CONFLICT;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNSUPPORTED;

/**
 * Immutable accepted sources with indexed ready executions. Composed stores add selected/routed
 * checkpoints on the same physical owner. Multipart recipes retain
 * original source identities, not a second copy of accepted or assembled payloads.
 */
public final class PostgresqlPendingMessageStore
        implements PendingMessageStore<StandardMessage>, PendingSelectionSource<StandardMessage>, IndexedMultipartSource {
    public static final String OPERATION_METRIC = "sendium.sms.storage.operation";
    static final String NEXT_READY_SQL = """
            SELECT execution_id, original_sources, assembled FROM sendium.message_execution
            WHERE status = 'ACCEPTED' AND claim_owner IS NULL AND priority = ? AND eligible_at <= ?
            ORDER BY eligible_at, sequence
            LIMIT ? FOR UPDATE
            """;
    static final String SOURCE_RECORDS_SQL = """
            SELECT source_id, payload, initially_held, priority FROM sendium.message_source WHERE source_id = ANY (?)
            """;
    static final String EXECUTION_SOURCES_SQL =
            "SELECT execution_id, source_id FROM sendium.message_execution_source WHERE execution_id = ANY (?)";
    private static final Logger LOGGER = LoggerFactory.getLogger(PostgresqlPendingMessageStore.class);
    private static final String SOURCE_COLUMNS = "source_id, payload, initially_held, priority";
    final PostgresqlOutboundDatabase database;
    private final int capacity;
    private final Function<? super StandardMessage, Instant> eligibleAt;
    private final PendingRecordCodec codec = new PendingRecordCodec();
    private final PostgresqlMultipartStore multipart = new PostgresqlMultipartStore(this);
    private final Clock clock;
    private final UUID claimOwner = UUID.randomUUID();
    private long retained;
    private Object selectorOwner;
    private Object routedOwner;
    private final MeterRegistry metrics;
    private final Map<String, Timer> timers = new ConcurrentHashMap<>();

    public PostgresqlPendingMessageStore(DataSource source, int capacity) {
        this(source, capacity, Clock.systemUTC(), ignored -> Instant.MIN);
    }

    public PostgresqlPendingMessageStore(DataSource source, int capacity, Clock clock) {
        this(source, capacity, clock, ignored -> Instant.MIN);
    }

    public PostgresqlPendingMessageStore(DataSource source, int capacity, Clock clock, MeterRegistry metrics) {
        this(source, capacity, clock, ignored -> Instant.MIN, metrics);
    }

    /** Eligibility runs locally at ready publication; it must not block or call back into storage. */
    public PostgresqlPendingMessageStore(DataSource source, int capacity,
                                        Function<? super StandardMessage, Instant> eligibleAt) {
        this(source, capacity, Clock.systemUTC(), eligibleAt);
    }

    public PostgresqlPendingMessageStore(DataSource source, int capacity, Clock clock,
                                        Function<? super StandardMessage, Instant> eligibleAt) {
        this(source, capacity, clock, eligibleAt, null);
    }

    public PostgresqlPendingMessageStore(DataSource source, int capacity, Clock clock,
                                        Function<? super StandardMessage, Instant> eligibleAt, MeterRegistry metrics) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("pendingConfiguration|error|reason:nonPositiveCapacity");
        }
        database = new PostgresqlOutboundDatabase(source);
        this.capacity = capacity;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.eligibleAt = Objects.requireNonNull(eligibleAt, "eligibleAt");
        this.metrics = metrics;
        if (metrics != null) {
            Gauge.builder("sendium.sms.pending.sources", this, store -> store.withLock(() ->
                            store.status().state() == State.READY ? (double) store.retained : Double.NaN))
                    .description("Retained accepted sources, including selected/routed ownership")
                    .tag("backend", "postgresql").register(metrics);
        }
    }

    @Override
    public void open() {
        measured("open", () -> {
            if (database.open()) {
                long started = System.nanoTime();
                try {
                    retained = database.transaction(PENDING, "pendingRecovery", connection -> {
                        long count = 0;
                        try (var statement = connection.prepareStatement(
                                """
                                SELECT s.source_id, s.payload, s.initially_held, s.priority, m.source_id AS member_source
                                FROM sendium.message_source s LEFT JOIN sendium.multipart_member m USING (source_id)
                                """)) {
                            statement.setFetchSize(100);
                            try (var rows = statement.executeQuery()) {
                                while (rows.next()) {
                                    var record = readSource(rows);
                                    if (record.multipart() != null || rows.getObject("member_source") != null) {
                                        multipart.validateRecord(connection, record);
                                    }
                                    count++;
                                }
                            }
                        }
                        validateOwnership(connection);
                        multipart.validate(connection);
                        PostgresqlSelectedRouterStore.validateSnapshots(connection);
                        PostgresqlRoutedWorkStore.validateSnapshots(connection);
                        try (var statement = connection.prepareStatement(
                                "UPDATE sendium.message_execution SET claim_owner = NULL WHERE claim_owner IS NOT NULL")) {
                            statement.executeUpdate();
                        }
                        return count;
                    });
                    LOGGER.info("pendingRecovery|success|backend:postgresql|retainedSources:{}|durationMs:{}", retained,
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                } catch (RuntimeException failure) {
                    database.failClosed(failure);
                    throw failure;
                }
            }
            return null;
        });
    }

    private static void validateOwnership(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT EXISTS (
                    SELECT 1 FROM sendium.message_execution e
                    WHERE e.status <> 'SOURCES_REMOVED' AND NOT EXISTS (
                        SELECT 1 FROM sendium.message_execution_source m WHERE m.execution_id = e.execution_id)
                    OR e.status = 'SOURCES_REMOVED' AND EXISTS (
                        SELECT 1 FROM sendium.message_execution_source m WHERE m.execution_id = e.execution_id)
                ) OR EXISTS (
                    SELECT 1 FROM sendium.message_source s
                    WHERE NOT s.initially_held AND NOT EXISTS (
                        SELECT 1 FROM sendium.message_execution_source m WHERE m.source_id = s.source_id)
                ) OR EXISTS (
                    SELECT 1 FROM sendium.message_execution e
                    JOIN sendium.message_execution_source m USING (execution_id)
                    JOIN sendium.message_source s USING (source_id)
                    WHERE e.status IN ('ACCEPTED', 'SELECTED') AND e.original_sources IS NULL AND
                        (s.initially_held OR s.priority <> e.priority OR
                            (SELECT count(*) FROM sendium.message_execution_source x
                             WHERE x.execution_id = e.execution_id) <> 1)
                )
                """);
             var row = statement.executeQuery()) {
            if (!row.next() || row.getBoolean(1)) {
                throw invalidState("pendingRecovery", "orphanedOwnership");
            }
        }
    }

    @Override
    public Status status() {
        return database.status();
    }

    @Override
    public SourceId admit(SourceId source, StandardMessage message) {
        return measured("admit", () -> admitSource(source, message, false));
    }

    @Override
    public SourceId admitHeld(SourceId source, StandardMessage message) {
        return measured("admit_held", () -> admitSource(source, message, true));
    }

    private SourceId admitSource(SourceId source, StandardMessage message, boolean held) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(message, "message");
        return withLock(() -> {
            boolean inserted = database.transaction(PENDING, "pendingAdmission", connection -> {
                if (contains(connection, source)) {
                    return false;
                }
                if (retained >= capacity) {
                    throw new OutboundStorageException(PENDING, CAPACITY_EXCEEDED,
                            "pendingAdmission|error|sourceId:" + source.value() + "|reason:capacityExceeded");
                }
                PendingSourceRecord record = capture(source, message, held);
                OffsetDateTime available = held ? null : eligibility(record.message().restore());
                insertSource(connection, record);
                if (!held) {
                    UUID selection = UUID.randomUUID();
                    try (var statement = connection.prepareStatement("""
                            INSERT INTO sendium.message_execution (execution_id, priority, eligible_at) VALUES (?, ?, ?)
                            """)) {
                        statement.setObject(1, selection);
                        statement.setInt(2, record.message().priority());
                        statement.setObject(3, available);
                        statement.executeUpdate();
                    }
                    try (var statement = connection.prepareStatement("""
                            INSERT INTO sendium.message_execution_source (execution_id, source_id) VALUES (?, ?)
                            """)) {
                        statement.setObject(1, selection);
                        statement.setObject(2, source.value());
                        statement.executeUpdate();
                    }
                }
                return true;
            });
            if (inserted) {
                retained++;
                database.changed.signalAll();
            }
            return source;
        });
    }

    List<PostgresqlAdmissionBatch.Outcome> admitBatch(List<PostgresqlAdmissionBatch.Request> requests,
                                                    BiConsumer<Integer, PostgresqlAdmissionBatch.Request> beforeAcceptance) {
        return measured("admit_batch", () -> withLock(() -> {
            var prepared = new ArrayList<PreparedAdmission>();
            var outcomes = database.transaction(PENDING, "pendingAdmission", connection -> {
                var existing = new HashSet<SourceId>();
                var terminal = new HashSet<SourceId>();
                var ids = connection.createArrayOf("uuid", requests.stream().map(request -> request.source().value()).toArray(UUID[]::new));
                try {
                    try (var statement = connection.prepareStatement(
                            "SELECT source_id FROM sendium.message_source WHERE source_id = ANY (?)")) {
                        statement.setArray(1, ids);
                        try (var rows = statement.executeQuery()) {
                            while (rows.next()) {
                                existing.add(new SourceId(rows.getObject(1, UUID.class)));
                            }
                        }
                    }
                    try (var statement = connection.prepareStatement("""
                            SELECT source_id FROM unnest(?::uuid[]) AS requested(source_id)
                            WHERE EXISTS (SELECT 1 FROM sendium.message_execution
                                WHERE status = 'SOURCES_REMOVED' AND cleanup_sources @> ARRAY[requested.source_id]::uuid[])
                            """)) {
                        statement.setArray(1, ids);
                        try (var rows = statement.executeQuery()) {
                            while (rows.next()) {
                                terminal.add(new SourceId(rows.getObject(1, UUID.class)));
                            }
                        }
                    }
                } finally {
                    ids.free();
                }
                var results = new ArrayList<PostgresqlAdmissionBatch.Outcome>();
                for (int index = 0; index < requests.size(); index++) {
                    var request = requests.get(index);
                    var source = request.source();
                    OutboundStorageException failure = null;
                    if (existing.contains(source)) {
                        failure = admissionFailure(beforeAcceptance, index, request);
                    } else {
                        if (retained + prepared.size() >= capacity) {
                            failure = new OutboundStorageException(PENDING, CAPACITY_EXCEEDED,
                                    "pendingAdmission|error|sourceId:" + source.value() + "|reason:capacityExceeded");
                        } else {
                            try {
                                var record = capture(source, request.message(), request.held());
                                var available = request.held() ? null : eligibility(record.message().restore());
                                if (terminal.contains(source)) {
                                    failure = new OutboundStorageException(PENDING, INVALID_TRANSITION,
                                            "pendingAdmission|error|reason:sourceRetainedByTerminalCleanup");
                                } else {
                                    var item = new PreparedAdmission(record, codec.encode(record), available,
                                            request.held() ? null : UUID.randomUUID());
                                    failure = admissionFailure(beforeAcceptance, index, request);
                                    if (failure == null) {
                                        prepared.add(item);
                                        existing.add(source);
                                    }
                                }
                            } catch (OutboundStorageException unsupported) {
                                if (unsupported.reason() != UNSUPPORTED) {
                                    throw unsupported;
                                }
                                failure = unsupported;
                            }
                        }
                    }
                    results.add(new PostgresqlAdmissionBatch.Outcome(source, failure));
                }
                insertAdmissions(connection, prepared);
                return List.copyOf(results);
            });
            // Neither capacity accounting nor any caller-visible success is published before commit.
            if (!prepared.isEmpty()) {
                retained += prepared.size();
                database.changed.signalAll();
            }
            return outcomes;
        }));
    }

    private static OutboundStorageException admissionFailure(
            BiConsumer<Integer, PostgresqlAdmissionBatch.Request> beforeAcceptance, int index, PostgresqlAdmissionBatch.Request request) {
        try {
            beforeAcceptance.accept(index, request);
            return null;
        } catch (OutboundStorageException rejected) {
            return rejected;
        }
    }

    private static void insertAdmissions(Connection connection, List<PreparedAdmission> prepared) throws SQLException {
        if (prepared.isEmpty()) {
            return;
        }
        try (var sources = connection.prepareStatement("""
                INSERT INTO sendium.message_source (source_id, initially_held, priority, payload) VALUES (?, ?, ?, ?)
                """);
             var executions = connection.prepareStatement("""
                     INSERT INTO sendium.message_execution (execution_id, priority, eligible_at) VALUES (?, ?, ?)
                     """);
             var memberships = connection.prepareStatement("""
                     INSERT INTO sendium.message_execution_source (execution_id, source_id) VALUES (?, ?)
                     """)) {
            int ready = 0;
            for (var item : prepared) {
                sources.setObject(1, item.record().source().value());
                sources.setBoolean(2, item.selection() == null);
                sources.setInt(3, item.record().message().priority());
                sources.setBytes(4, item.payload());
                sources.addBatch();
                if (item.selection() != null) {
                    executions.setObject(1, item.selection());
                    executions.setInt(2, item.record().message().priority());
                    executions.setObject(3, item.available());
                    executions.addBatch();
                    memberships.setObject(1, item.selection());
                    memberships.setObject(2, item.record().source().value());
                    memberships.addBatch();
                    ready++;
                }
            }
            requireInserted(sources.executeBatch(), prepared.size());
            if (ready > 0) {
                requireInserted(executions.executeBatch(), ready);
                requireInserted(memberships.executeBatch(), ready);
            }
        }
    }

    private static void requireInserted(int[] counts, int expected) {
        if (counts.length != expected) {
            throw invalidState("pendingAdmission", "incompleteBatch");
        }
        for (int count : counts) {
            if (count != 1 && count != Statement.SUCCESS_NO_INFO) {
                throw invalidState("pendingAdmission", "incompleteBatch");
            }
        }
    }

    void insertSource(Connection connection, PendingSourceRecord record) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT 1 FROM sendium.message_execution
                WHERE status = 'SOURCES_REMOVED' AND cleanup_sources @> ARRAY[?]::uuid[] LIMIT 1
                """)) {
            statement.setObject(1, record.source().value());
            try (var row = statement.executeQuery()) {
                if (row.next()) {
                    throw new OutboundStorageException(PENDING, INVALID_TRANSITION,
                            "pendingAdmission|error|reason:sourceRetainedByTerminalCleanup");
                }
            }
        }
        try (var statement = connection.prepareStatement("""
                INSERT INTO sendium.message_source (source_id, initially_held, priority, payload) VALUES (?, ?, ?, ?)
                """)) {
            statement.setObject(1, record.source().value());
            statement.setBoolean(2, record.disposition() == PendingSourceRecord.Disposition.HELD);
            statement.setInt(3, record.message().priority());
            statement.setBytes(4, codec.encode(record));
            statement.executeUpdate();
        }
    }

    private static PendingSourceRecord capture(SourceId source, StandardMessage message, boolean held) {
        try {
            var record = new PendingSourceRecord(source, held ? PendingSourceRecord.Disposition.HELD :
                    PendingSourceRecord.Disposition.READY, PendingMessageData.capture(message));
            if (record.message().priority() < 1 || record.message().priority() > 3) {
                throw new IllegalArgumentException("Invalid priority");
            }
            return record;
        } catch (IllegalArgumentException | OutboundStorageException failure) {
            throw new OutboundStorageException(PENDING, UNSUPPORTED,
                    "pendingAdmission|error|sourceId:" + source.value() + "|reason:unsupportedEnvelope", failure);
        }
    }

    OffsetDateTime eligibility(StandardMessage message) {
        try {
            return timestamp(Objects.requireNonNull(eligibleAt.apply(message), "eligibleAt result"));
        } catch (RuntimeException failure) {
            throw new OutboundStorageException(PENDING, UNSUPPORTED,
                    "pendingEligibility|error|reason:unsupportedEligibility", failure);
        }
    }

    static OffsetDateTime timestamp(Instant value) {
        return value.equals(Instant.MIN) ? OffsetDateTime.MIN :
                value.equals(Instant.MAX) ? OffsetDateTime.MAX : value.atOffset(ZoneOffset.UTC);
    }

    @Override
    public Optional<StandardMessage> find(SourceId source) {
        Objects.requireNonNull(source, "source");
        return measured("find", () -> database.transaction(PENDING, "pendingFind",
                connection -> findRecord(connection, source).map(record -> record.message().restore())));
    }

    Optional<PendingSourceRecord> findRecord(Connection connection, SourceId source) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT " + SOURCE_COLUMNS + " FROM sendium.message_source WHERE source_id = ?")) {
            statement.setObject(1, source.value());
            try (var row = statement.executeQuery()) {
                return row.next() ? Optional.of(readSource(row)) : Optional.empty();
            }
        }
    }

    private PendingSourceRecord readSource(ResultSet row) throws SQLException {
        var source = new SourceId(row.getObject("source_id", UUID.class));
        var record = codec.decode(row.getBytes("payload"));
        if (!record.source().equals(source) ||
                (record.disposition() == PendingSourceRecord.Disposition.HELD) != row.getBoolean("initially_held") ||
                record.message().priority() != row.getInt("priority")) {
            throw invalidState("pendingRead", "inconsistentEnvelope");
        }
        return record;
    }

    @Override
    public List<SourceId> sourcesAfter(SourceId afterExclusive, int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("pendingTraversal|error|reason:nonPositiveLimit");
        }
        return measured("sources_after", () -> database.transaction(PENDING, "pendingTraversal", connection -> {
            String cursor = afterExclusive == null ? "" : "WHERE (source_msb, source_lsb) > (?, ?) ";
            try (var statement = connection.prepareStatement("SELECT source_id FROM sendium.message_source " +
                    cursor + "ORDER BY source_msb, source_lsb LIMIT ?")) {
                int index = 1;
                if (afterExclusive != null) {
                    statement.setLong(index++, afterExclusive.value().getMostSignificantBits());
                    statement.setLong(index++, afterExclusive.value().getLeastSignificantBits());
                }
                statement.setInt(index, limit);
                var page = new ArrayList<SourceId>();
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        page.add(new SourceId(rows.getObject(1, UUID.class)));
                    }
                }
                return List.copyOf(page);
            }
        }));
    }

    @Override
    public void complete(Set<SourceId> sources) {
        Set<SourceId> checked = Set.copyOf(sources);
        measured("complete", () -> {
            int removed = database.transaction(PENDING, "pendingComplete", connection -> completeSources(connection, checked));
            sourcesCompleted(removed);
            return null;
        });
    }

    int completeSources(Connection connection, Set<SourceId> checked) throws SQLException {
        var ids = connection.createArrayOf("uuid", checked.stream().map(SourceId::value).toArray(UUID[]::new));
        try {
            var groups = new HashSet<UUID>();
            try (var statement = connection.prepareStatement("""
                    SELECT 1 FROM sendium.message_execution e
                    JOIN sendium.message_execution_source m USING (execution_id)
                    WHERE m.source_id = ANY (?) AND e.status = 'DESTINATION_ASSIGNED' LIMIT 1
                    """)) {
                statement.setArray(1, ids);
                try (var row = statement.executeQuery()) {
                    if (row.next()) {
                        throw new OutboundStorageException(PENDING, INVALID_TRANSITION,
                                "pendingComplete|error|reason:nonterminalRoutedWork");
                    }
                }
            }
            try (var statement = connection.prepareStatement(
                    "SELECT DISTINCT group_id FROM sendium.multipart_member WHERE source_id = ANY (?)")) {
                statement.setArray(1, ids);
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        groups.add(rows.getObject(1, UUID.class));
                    }
                }
            }
            if (!groups.isEmpty()) {
                multipart.beforeComplete(connection, ids);
            }
            try (var statement = connection.prepareStatement("""
                    SELECT 1 FROM sendium.message_execution_source m
                    WHERE m.execution_id IN (
                        SELECT execution_id FROM sendium.message_execution_source WHERE source_id = ANY (?))
                    AND NOT (m.source_id = ANY (?))
                    LIMIT 1
                    """)) {
                statement.setArray(1, ids);
                statement.setArray(2, ids);
                try (var row = statement.executeQuery()) {
                    if (row.next()) {
                        throw new OutboundStorageException(PENDING, INVALID_TRANSITION,
                                "pendingComplete|error|reason:partialExecutionSources");
                    }
                }
            }
            // Move terminal cleanup ownership before deleting accepted envelopes, atomically.
            try (var statement = connection.prepareStatement("""
                    UPDATE sendium.message_execution e
                    SET status = 'SOURCES_REMOVED', cleanup_sources = ARRAY(
                        SELECT source_id FROM sendium.message_execution_source m WHERE m.execution_id = e.execution_id)
                    WHERE e.status = 'OUTBOUND_COMPLETE' AND e.execution_id IN (
                        SELECT execution_id FROM sendium.message_execution_source WHERE source_id = ANY (?))
                    """)) {
                statement.setArray(1, ids);
                statement.executeUpdate();
            }
            try (var statement = connection.prepareStatement("""
                    DELETE FROM sendium.message_execution_source m
                    USING sendium.message_execution e
                    WHERE m.execution_id = e.execution_id AND e.status = 'SOURCES_REMOVED' AND m.source_id = ANY (?)
                    """)) {
                statement.setArray(1, ids);
                statement.executeUpdate();
            }
            try (var statement = connection.prepareStatement("""
                    DELETE FROM sendium.message_execution WHERE status IN ('ACCEPTED', 'SELECTED') AND execution_id IN (
                        SELECT execution_id FROM sendium.message_execution_source WHERE source_id = ANY (?))
                    """)) {
                statement.setArray(1, ids);
                statement.executeUpdate();
            }
            try (var statement = connection.prepareStatement("DELETE FROM sendium.message_source WHERE source_id = ANY (?)")) {
                statement.setArray(1, ids);
                int count = statement.executeUpdate();
                multipart.afterComplete(connection, groups);
                return count;
            }
        } finally {
            ids.free();
        }
    }

    void sourcesCompleted(int removed) {
        retained -= removed;
    }

    @Override
    public boolean stageNext(Instant now, Consumer<Selected<StandardMessage>> publication) {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(publication, "publication");
        return measured("select", () -> {
            Selected<StandardMessage> selected = database.transaction(Role.ROUTER_QUEUE, "pendingSelection", connection -> {
                var prepared = prepareNext(connection, now);
                if (prepared == null) {
                    return null;
                }
                try (var statement = connection.prepareStatement(
                        "UPDATE sendium.message_execution SET claim_owner = ? WHERE execution_id = ?")) {
                    statement.setObject(1, claimOwner);
                    statement.setObject(2, prepared.id().value());
                    statement.executeUpdate();
                }
                return prepared;
            });
            if (selected == null) {
                return false;
            }
            try {
                // No transaction is held across the in-process selected-store publication callback.
                publication.accept(selected);
            } catch (RuntimeException failure) {
                throw database.fail(Role.ROUTER_QUEUE, "pendingPublication", failure);
            }
            return true;
        });
    }

    /** Prepares one locked ACCEPTED execution inside the caller's transaction; never commits or claims it. */
    Selected<StandardMessage> prepareNext(Connection connection, Instant now) throws SQLException {
        var batch = prepareBatch(connection, now, 1);
        return batch.isEmpty() ? null : batch.getFirst();
    }

    /** Locks a bounded priority window and loads ordinary envelopes without per-execution queries. */
    List<Selected<StandardMessage>> prepareBatch(Connection connection, Instant now, int limit) throws SQLException {
        if (limit <= 0) {
            throw new IllegalArgumentException("pendingSelection|error|reason:nonPositiveLimit");
        }
        var executions = new ArrayList<ReadyExecution>();
        for (int priority = 3; priority >= 1 && executions.size() < limit; priority--) {
            try (var statement = connection.prepareStatement(NEXT_READY_SQL)) {
                statement.setInt(1, priority);
                statement.setObject(2, timestamp(now));
                statement.setInt(3, limit - executions.size());
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        executions.add(new ReadyExecution(rows.getObject(1, UUID.class), priority,
                                PostgresqlMultipartStore.originals(rows), rows.getBoolean("assembled")));
                    }
                }
            }
        }
        if (executions.isEmpty()) {
            return List.of();
        }
        var sources = executionSources(connection, executions.stream().map(ReadyExecution::identity).toList());
        var ordinarySources = new HashSet<SourceId>();
        for (var execution : executions) {
            var owned = sources.getOrDefault(execution.identity(), Set.of());
            if (owned.isEmpty()) {
                throw invalidState("pendingSelection", "missingExecutionSources");
            }
            if (execution.originals().isEmpty()) {
                if (owned.size() != 1) {
                    throw invalidState("pendingSelection", "invalidOrdinarySources");
                }
                ordinarySources.addAll(owned);
            }
        }
        var records = findRecords(connection, ordinarySources);
        var prepared = new ArrayList<Selected<StandardMessage>>();
        for (var execution : executions) {
            var owned = sources.get(execution.identity());
            StandardMessage message;
            if (execution.originals().isEmpty()) {
                var record = records.get(owned.iterator().next());
                if (record == null) {
                    throw invalidState("pendingSelection", "missingSource");
                }
                message = record.message().restore();
            } else {
                message = multipart.prepare(connection, execution.originals(), execution.assembled());
            }
            if (message.priority != execution.priority()) {
                throw invalidState("pendingSelection", "inconsistentPriorityOrSources");
            }
            prepared.add(new Selected<>(new ExecutionId(execution.identity()), owned, message));
        }
        return List.copyOf(prepared);
    }

    private Map<SourceId, PendingSourceRecord> findRecords(Connection connection, Set<SourceId> sources) throws SQLException {
        if (sources.isEmpty()) {
            return Map.of();
        }
        var ids = connection.createArrayOf("uuid", sources.stream().map(SourceId::value).toArray(UUID[]::new));
        try (var statement = connection.prepareStatement(SOURCE_RECORDS_SQL)) {
            statement.setArray(1, ids);
            var records = new HashMap<SourceId, PendingSourceRecord>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var record = readSource(rows);
                    records.put(record.source(), record);
                }
            }
            return records;
        } finally {
            ids.free();
        }
    }

    static Map<UUID, Set<SourceId>> executionSources(Connection connection, List<UUID> selections) throws SQLException {
        var ids = connection.createArrayOf("uuid", selections.toArray(UUID[]::new));
        try (var statement = connection.prepareStatement(EXECUTION_SOURCES_SQL)) {
            statement.setArray(1, ids);
            var sources = new HashMap<UUID, Set<SourceId>>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    sources.computeIfAbsent(rows.getObject("execution_id", UUID.class), ignored -> new HashSet<>())
                            .add(new SourceId(rows.getObject("source_id", UUID.class)));
                }
            }
            return sources;
        } finally {
            ids.free();
        }
    }

    static Set<SourceId> executionSources(Connection connection, UUID selection) throws SQLException {
        var sources = new HashSet<SourceId>();
        try (var statement = connection.prepareStatement(
                "SELECT source_id FROM sendium.message_execution_source WHERE execution_id = ?")) {
            statement.setObject(1, selection);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    sources.add(new SourceId(rows.getObject(1, UUID.class)));
                }
            }
        }
        return Set.copyOf(sources);
    }

    @Override
    public ReentrantLock selectionLock() {
        return database.lock;
    }

    @Override
    public Condition selectionChanged() {
        return database.changed;
    }

    @Override
    public void requireReady(Role role) {
        database.requireReady(role);
    }

    @Override
    public void attachSelector(Object owner) {
        withLock(() -> {
            database.requireReady(Role.ROUTER_QUEUE);
            if (selectorOwner != null && selectorOwner != owner) {
                throw new OutboundStorageException(Role.ROUTER_QUEUE, OWNERSHIP_CONFLICT,
                        "pendingSelection|error|reason:selectorAlreadyAttached");
            }
            if (!(owner instanceof PostgresqlSelectedRouterStore)) {
                database.transaction(Role.ROUTER_QUEUE, "selectedRecovery", connection -> {
                    try (var statement = connection.prepareStatement(
                            "SELECT 1 FROM sendium.message_execution WHERE selected_snapshot IS NOT NULL LIMIT 1");
                         var row = statement.executeQuery()) {
                        if (row.next()) {
                            throw new OutboundStorageException(Role.ROUTER_QUEUE, UNSUPPORTED,
                                    "selectedRecovery|error|reason:outstandingSelectedWork|fallback:none");
                        }
                    }
                    return null;
                });
            }
            selectorOwner = Objects.requireNonNull(owner, "owner");
            return null;
        });
    }

    @Override
    public boolean contains(SourceId source) {
        return measured("contains", () -> database.transaction(PENDING, "pendingContains", connection -> contains(connection, source)));
    }

    private static boolean contains(Connection connection, SourceId source) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT 1 FROM sendium.message_source WHERE source_id = ?")) {
            statement.setObject(1, source.value());
            try (var row = statement.executeQuery()) {
                return row.next();
            }
        }
    }

    void attachRouted(Object owner) {
        measured("routed_attach", () -> {
            requireReady(Role.ROUTED_WORK);
            if (routedOwner != null && routedOwner != owner) {
                throw new OutboundStorageException(Role.ROUTED_WORK, OWNERSHIP_CONFLICT,
                        "routedOwnership|error|reason:routedStoreAlreadyAttached");
            }
            routedOwner = Objects.requireNonNull(owner, "owner");
            return null;
        });
    }

    /** Reject a profile that would ignore retained assignments, including terminal cleanup receipts. */
    public void requireRoutedBackend(boolean durable) {
        if (!durable) {
            measured("routed_profile", () -> database.transaction(Role.ROUTED_WORK, "routedRecovery", connection -> {
                try (var statement = connection.prepareStatement(
                         "SELECT 1 FROM sendium.message_execution WHERE routed_snapshot IS NOT NULL LIMIT 1");
                     var row = statement.executeQuery()) {
                    if (row.next()) {
                        throw new OutboundStorageException(Role.ROUTED_WORK, UNSUPPORTED,
                                "routedRecovery|error|reason:outstandingRoutedWork|fallback:none");
                    }
                }
                return null;
            }));
        }
    }

    @Override
    public StandardMessage snapshot(StandardMessage message, Role role) {
        try {
            return PendingMessageData.capture(message).restore();
        } catch (OutboundStorageException failure) {
            throw new OutboundStorageException(role, failure.reason(), "pendingProjection|error|reason:unsupportedPayload", failure);
        }
    }

    @Override
    public MultipartMembership admitPart(SourceId source, StandardMessage message, Duration timeout) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("pendingMultipartAdmission|error|reason:nonPositiveTimeout");
        }
        return measured("admit_part", () -> {
            boolean[] inserted = {false};
            var membership = database.transaction(PENDING, "pendingMultipartAdmission", connection -> {
                var existing = findRecord(connection, source);
                if (existing.isPresent()) {
                    if (existing.orElseThrow().multipart() == null) {
                        throw new OutboundStorageException(PENDING, INVALID_TRANSITION,
                                "pendingMultipartAdmission|error|sourceId:" + source.value() + "|reason:sourceHasNoMembership");
                    }
                    return existing.orElseThrow().multipart();
                }
                if (retained >= capacity) {
                    throw new OutboundStorageException(PENDING, CAPACITY_EXCEEDED,
                            "pendingAdmission|error|sourceId:" + source.value() + "|reason:capacityExceeded");
                }
                var result = multipart.admit(connection, capture(source, message, true), clock.instant(), timeout);
                inserted[0] = true;
                return result;
            });
            if (inserted[0]) {
                retained++;
                database.changed.signalAll();
            }
            return membership;
        });
    }

    @Override
    public Optional<MultipartMembership> findMultipart(SourceId source) {
        Objects.requireNonNull(source, "source");
        return measured("find_multipart", () -> database.transaction(PENDING, "pendingMultipartFind", connection -> multipart.find(connection, source)));
    }

    @Override
    public List<SourceId> multipartSources(UUID groupId) {
        Objects.requireNonNull(groupId, "groupId");
        return measured("multipart_sources", () -> database.transaction(PENDING, "pendingMultipartSources",
                connection -> multipart.sources(connection, groupId)));
    }

    @Override
    public void makeHeldReady(Set<SourceId> sources, StandardMessage message) {
        measured("publish_held", () -> {
            database.requireReady(PENDING);
            throw new OutboundStorageException(PENDING, UNSUPPORTED, "pendingPublication|error|reason:arbitraryPayloadUnsupported");
        });
    }

    @Override
    public void makeMultipartReady(Set<SourceId> originals) {
        var checked = Set.copyOf(originals);
        measured("publish_held", () -> database.transaction(PENDING, "pendingPublication", connection -> {
            multipart.publish(connection, checked);
            database.changed.signalAll();
            return null;
        }));
    }

    @Override
    public List<UUID> dueMultipartGroups(Instant now, int limit) {
        Objects.requireNonNull(now, "now");
        if (limit <= 0) {
            throw new IllegalArgumentException("pendingMultipartRecovery|error|reason:nonPositiveLimit");
        }
        return measured("due_groups", () -> database.transaction(PENDING, "pendingMultipartDue", connection -> multipart.due(connection, now, limit)));
    }

    @Override
    public Optional<Group> multipartGroup(UUID group) {
        Objects.requireNonNull(group, "group");
        return measured("multipart_group", () -> database.transaction(PENDING, "pendingMultipartGroup", connection -> multipart.group(connection, group)));
    }

    @Override
    public void scheduleMultipartGroup(UUID group, Instant due) {
        Objects.requireNonNull(group, "group");
        Objects.requireNonNull(due, "due");
        measured("schedule_group", () -> database.transaction(PENDING, "pendingMultipartSchedule", connection -> {
            multipart.schedule(connection, group, due);
            return null;
        }));
    }

    @Override
    public void finishMultipartGroup(UUID group) {
        Objects.requireNonNull(group, "group");
        measured("finish_group", () -> database.transaction(PENDING, "pendingMultipartFinish", connection -> {
            multipart.schedule(connection, group, null);
            return null;
        }));
    }

    @Override
    public void close() {
        measured("close", () -> {
            database.close();
            return null;
        });
    }

    <T> T measured(String operation, Supplier<T> action) {
        if (metrics == null) {
            return withLock(action);
        }
        long started = System.nanoTime();
        String outcome = "success";
        String reason = "NONE";
        try {
            return withLock(action);
        } catch (RuntimeException | Error failure) {
            outcome = "error";
            reason = failure instanceof OutboundStorageException storage ? storage.reason().name() : "OTHER";
            throw failure;
        } finally {
            recordOperation(operation, started, outcome, reason);
        }
    }

    void recordOperation(String operation, long started, String outcome, String reason) {
        if (metrics != null) {
            timers.computeIfAbsent(operation + '/' + outcome + '/' + reason, ignored -> Timer.builder(OPERATION_METRIC)
                            .description("PostgreSQL outbound operation latency including lock wait")
                            .tags("backend", "postgresql", "operation", operation, "outcome", outcome, "reason", reason)
                            .register(metrics))
                    .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        }
    }

    private <T> T withLock(Supplier<T> operation) {
        database.lock.lock();
        try {
            return operation.get();
        } finally {
            database.lock.unlock();
        }
    }

    private static OutboundStorageException invalidState(String operation, String reason) {
        return new OutboundStorageException(PENDING, UNAVAILABLE, operation + "|error|backend:postgresql|reason:" + reason);
    }

    private record ReadyExecution(UUID identity, int priority, List<SourceId> originals, boolean assembled) { }

    private record PreparedAdmission(PendingSourceRecord record, byte[] payload, OffsetDateTime available, UUID selection) { }
}
