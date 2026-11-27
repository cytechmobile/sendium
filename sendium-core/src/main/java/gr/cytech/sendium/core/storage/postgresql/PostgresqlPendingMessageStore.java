package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.Selected;
import gr.cytech.sendium.core.outbound.OutboundWork.SelectionId;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import gr.cytech.sendium.core.storage.PendingMessageStore;
import gr.cytech.sendium.core.storage.internal.PendingSelectionSource;
import gr.cytech.sendium.core.storage.pending.MultipartMembership;
import gr.cytech.sendium.core.storage.pending.PendingMessageData;
import gr.cytech.sendium.core.storage.pending.PendingRecordCodec;
import gr.cytech.sendium.core.storage.pending.PendingSourceRecord;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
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
 * Immutable accepted sources with indexed ready executions. Only current in-process selection claims
 * are written here; they do not promise durable selected/routed snapshots. Multipart admission and
 * publication are explicitly unavailable until their transactional implementation is supplied.
 */
public final class PostgresqlPendingMessageStore
        implements PendingMessageStore<StandardMessage>, PendingSelectionSource<StandardMessage> {
    static final String NEXT_READY_SQL = """
            SELECT selection_id FROM sendium.message_execution
            WHERE claim_owner IS NULL AND priority = ? AND eligible_at <= ?
            ORDER BY eligible_at, sequence
            LIMIT 1 FOR UPDATE
            """;
    private static final String SOURCE_COLUMNS = "source_id, payload, initially_held, priority";
    final PostgresqlOutboundDatabase database;
    private final int capacity;
    private final Function<? super StandardMessage, Instant> eligibleAt;
    private final PendingRecordCodec codec = new PendingRecordCodec();
    private final UUID claimOwner = UUID.randomUUID();
    private long retained;
    private Object selectorOwner;

    public PostgresqlPendingMessageStore(DataSource source, int capacity) {
        this(source, capacity, ignored -> Instant.MIN);
    }

    /** Eligibility runs locally at ready publication; it must not block or call back into storage. */
    public PostgresqlPendingMessageStore(DataSource source, int capacity,
                                        Function<? super StandardMessage, Instant> eligibleAt) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("pendingConfiguration|error|reason:nonPositiveCapacity");
        }
        database = new PostgresqlOutboundDatabase(source);
        this.capacity = capacity;
        this.eligibleAt = Objects.requireNonNull(eligibleAt, "eligibleAt");
    }

    @Override
    public void open() {
        withLock(() -> {
            if (database.open()) {
                try {
                    retained = database.transaction(PENDING, "pendingRecovery", connection -> {
                        long count = 0;
                        try (var statement = connection.prepareStatement(
                                "SELECT " + SOURCE_COLUMNS + " FROM sendium.message_source")) {
                            statement.setFetchSize(100);
                            try (var rows = statement.executeQuery()) {
                                while (rows.next()) {
                                    readSource(rows);
                                    count++;
                                }
                            }
                        }
                        validateOwnership(connection);
                        try (var statement = connection.prepareStatement(
                                "UPDATE sendium.message_execution SET claim_owner = NULL WHERE claim_owner IS NOT NULL")) {
                            statement.executeUpdate();
                        }
                        return count;
                    });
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
                    WHERE NOT EXISTS (
                        SELECT 1 FROM sendium.message_execution_source m WHERE m.selection_id = e.selection_id)
                ) OR EXISTS (
                    SELECT 1 FROM sendium.message_source s
                    WHERE NOT s.initially_held AND NOT EXISTS (
                        SELECT 1 FROM sendium.message_execution_source m WHERE m.source_id = s.source_id)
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
        return admitSource(source, message, false);
    }

    @Override
    public SourceId admitHeld(SourceId source, StandardMessage message) {
        return admitSource(source, message, true);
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
                byte[] payload = codec.encode(record);
                OffsetDateTime available = held ? null : eligibility(record.message().restore());
                try (var statement = connection.prepareStatement("""
                        INSERT INTO sendium.message_source (source_id, initially_held, priority, payload)
                        VALUES (?, ?, ?, ?)
                        """)) {
                    statement.setObject(1, source.value());
                    statement.setBoolean(2, held);
                    statement.setInt(3, record.message().priority());
                    statement.setBytes(4, payload);
                    statement.executeUpdate();
                }
                if (!held) {
                    UUID selection = UUID.randomUUID();
                    try (var statement = connection.prepareStatement("""
                            INSERT INTO sendium.message_execution (selection_id, priority, eligible_at) VALUES (?, ?, ?)
                            """)) {
                        statement.setObject(1, selection);
                        statement.setInt(2, record.message().priority());
                        statement.setObject(3, available);
                        statement.executeUpdate();
                    }
                    try (var statement = connection.prepareStatement("""
                            INSERT INTO sendium.message_execution_source (selection_id, source_id) VALUES (?, ?)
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

    private OffsetDateTime eligibility(StandardMessage message) {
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
        return database.transaction(PENDING, "pendingFind", connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + SOURCE_COLUMNS + " FROM sendium.message_source WHERE source_id = ?")) {
                statement.setObject(1, source.value());
                try (var row = statement.executeQuery()) {
                    return row.next() ? Optional.of(readSource(row).message().restore()) : Optional.empty();
                }
            }
        });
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
        return database.transaction(PENDING, "pendingTraversal", connection -> {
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
        });
    }

    @Override
    public void complete(Set<SourceId> sources) {
        Set<SourceId> checked = Set.copyOf(sources);
        withLock(() -> {
            int removed = database.transaction(PENDING, "pendingComplete", connection -> {
                var ids = connection.createArrayOf("uuid", checked.stream().map(SourceId::value).toArray(UUID[]::new));
                try {
                    try (var statement = connection.prepareStatement("""
                            SELECT 1 FROM sendium.message_execution_source m
                            WHERE m.selection_id IN (
                                SELECT selection_id FROM sendium.message_execution_source WHERE source_id = ANY (?))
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
                    try (var statement = connection.prepareStatement("""
                            DELETE FROM sendium.message_execution WHERE selection_id IN (
                                SELECT selection_id FROM sendium.message_execution_source WHERE source_id = ANY (?))
                            """)) {
                        statement.setArray(1, ids);
                        statement.executeUpdate();
                    }
                    try (var statement = connection.prepareStatement("DELETE FROM sendium.message_source WHERE source_id = ANY (?)")) {
                        statement.setArray(1, ids);
                        return statement.executeUpdate();
                    }
                } finally {
                    ids.free();
                }
            });
            retained -= removed;
            return null;
        });
    }

    @Override
    public boolean stageNext(Instant now, Consumer<Selected<StandardMessage>> publication) {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(publication, "publication");
        return withLock(() -> {
            Selected<StandardMessage> selected = database.transaction(Role.ROUTER_QUEUE, "pendingSelection", connection -> {
                UUID identity = null;
                int selectedPriority = 0;
                for (int priority = 3; priority >= 1 && identity == null; priority--) {
                    try (var statement = connection.prepareStatement(NEXT_READY_SQL)) {
                        statement.setInt(1, priority);
                        statement.setObject(2, timestamp(now));
                        try (var row = statement.executeQuery()) {
                            if (row.next()) {
                                identity = row.getObject(1, UUID.class);
                                selectedPriority = priority;
                            }
                        }
                    }
                }
                if (identity == null) {
                    return null;
                }
                PendingSourceRecord record;
                try (var statement = connection.prepareStatement("""
                        SELECT s.source_id, s.payload, s.initially_held, s.priority
                        FROM sendium.message_execution_source m
                        JOIN sendium.message_source s ON s.source_id = m.source_id
                        WHERE m.selection_id = ?
                        """)) {
                    statement.setObject(1, identity);
                    try (var rows = statement.executeQuery()) {
                        if (!rows.next()) {
                            throw invalidState("pendingSelection", "missingSource");
                        }
                        record = readSource(rows);
                        if (record.message().priority() != selectedPriority) {
                            throw invalidState("pendingSelection", "inconsistentPriority");
                        }
                        if (rows.next()) {
                            throw invalidState("pendingSelection", "unsupportedAggregate");
                        }
                    }
                }
                try (var statement = connection.prepareStatement(
                        "UPDATE sendium.message_execution SET claim_owner = ? WHERE selection_id = ?")) {
                    statement.setObject(1, claimOwner);
                    statement.setObject(2, identity);
                    statement.executeUpdate();
                }
                return new Selected<>(new SelectionId(identity), Set.of(record.source()), record.message().restore());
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
            selectorOwner = Objects.requireNonNull(owner, "owner");
            return null;
        });
    }

    @Override
    public boolean contains(SourceId source) {
        return database.transaction(PENDING, "pendingContains", connection -> contains(connection, source));
    }

    private static boolean contains(Connection connection, SourceId source) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT 1 FROM sendium.message_source WHERE source_id = ?")) {
            statement.setObject(1, source.value());
            try (var row = statement.executeQuery()) {
                return row.next();
            }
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
        return unsupportedMultipart();
    }

    @Override
    public Optional<MultipartMembership> findMultipart(SourceId source) {
        return withLock(() -> {
            contains(Objects.requireNonNull(source, "source"));
            return Optional.empty();
        });
    }

    @Override
    public List<SourceId> multipartSources(UUID groupId) {
        return unsupportedMultipart();
    }

    @Override
    public void makeHeldReady(Set<SourceId> sources, StandardMessage message) {
        unsupportedMultipart();
    }

    private <T> T unsupportedMultipart() {
        return withLock(() -> {
            database.requireReady(PENDING);
            throw new OutboundStorageException(PENDING, UNSUPPORTED, "pendingMultipart|error|reason:notImplemented");
        });
    }

    @Override
    public void close() {
        database.close();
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
}
