package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import gr.cytech.sendium.core.storage.internal.IndexedMultipartSource.Group;
import gr.cytech.sendium.core.storage.pending.MultipartKey;
import gr.cytech.sendium.core.storage.pending.MultipartMembership;
import gr.cytech.sendium.core.storage.pending.PendingMultipartRecovery;
import gr.cytech.sendium.core.storage.pending.PendingSourceRecord;
import gr.cytech.sendium.util.MessageUtil;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import static gr.cytech.sendium.core.storage.OutboundStage.Role.PENDING;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.INVALID_TRANSITION;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNSUPPORTED;

/** SQL composition only: every operation runs inside the pending owner's same-session transaction. */
final class PostgresqlMultipartStore {
    private static final String MEMBERSHIP_SQL = """
            SELECT m.source_id, m.ordinal, m.original_source, g.*
            FROM sendium.multipart_member m JOIN sendium.multipart_group g USING (group_id)
            """;
    private final PostgresqlPendingMessageStore pending;

    PostgresqlMultipartStore(PostgresqlPendingMessageStore pending) {
        this.pending = pending;
    }

    MultipartMembership admit(Connection connection, PendingSourceRecord accepted, Instant now, Duration timeout) throws SQLException {
        MultipartKey key;
        int ordinal;
        Instant deadline = null;
        try {
            StandardMessage message = accepted.message().restore();
            key = MultipartKey.from(message);
            ordinal = MessageUtil.concatenation(message).orElseThrow().ordinal();
        } catch (IllegalArgumentException failure) {
            throw new OutboundStorageException(PENDING, UNSUPPORTED, "pendingMultipartAdmission|error|reason:invalidIdentity");
        }
        UUID group = null;
        long order = 0;
        try (var statement = connection.prepareStatement("""
                SELECT * FROM sendium.multipart_group
                WHERE key_hash = ? AND NOT closed
                    AND account_id IS NOT DISTINCT FROM ? AND system_id IS NOT DISTINCT FROM ?
                    AND sender IS NOT DISTINCT FROM ? AND recipient IS NOT DISTINCT FROM ?
                    AND reference_bits = ? AND reference = ? AND total = ? AND normalized_udh = ?
                    AND (deadline_seconds, deadline_nanos) > (?, ?)
                ORDER BY group_order LIMIT 1 FOR UPDATE
                """)) {
            statement.setBytes(1, hash(key));
            statement.setString(2, key.accountId());
            statement.setString(3, key.systemId());
            statement.setString(4, key.sender());
            statement.setString(5, key.recipient());
            statement.setInt(6, key.referenceBits());
            statement.setInt(7, key.reference());
            statement.setInt(8, key.total());
            statement.setString(9, key.normalizedUdh());
            statement.setLong(10, now.getEpochSecond());
            statement.setInt(11, now.getNano());
            try (var row = statement.executeQuery()) {
                if (row.next()) {
                    group = row.getObject("group_id", UUID.class);
                    order = row.getLong("group_order");
                    deadline = instant(row, "deadline");
                }
            }
        }
        if (group == null) {
            try {
                deadline = now.plus(timeout);
            } catch (DateTimeException | ArithmeticException failure) {
                throw new OutboundStorageException(PENDING, UNSUPPORTED, "pendingMultipartAdmission|error|reason:invalidDeadline");
            }
            group = UUID.randomUUID();
            try (var statement = connection.prepareStatement("""
                    INSERT INTO sendium.multipart_group
                        (group_id, key_hash, account_id, system_id, sender, recipient, reference_bits,
                         reference, total, normalized_udh, deadline_seconds, deadline_nanos, due_seconds, due_nanos)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING group_order
                    """)) {
                statement.setObject(1, group);
                statement.setBytes(2, hash(key));
                statement.setString(3, key.accountId());
                statement.setString(4, key.systemId());
                statement.setString(5, key.sender());
                statement.setString(6, key.recipient());
                statement.setInt(7, key.referenceBits());
                statement.setInt(8, key.reference());
                statement.setInt(9, key.total());
                statement.setString(10, key.normalizedUdh());
                statement.setLong(11, deadline.getEpochSecond());
                statement.setInt(12, deadline.getNano());
                statement.setLong(13, deadline.getEpochSecond());
                statement.setInt(14, deadline.getNano());
                try (var row = statement.executeQuery()) {
                    row.next();
                    order = row.getLong(1);
                }
            }
        }
        SourceId original = accepted.source();
        try (var statement = connection.prepareStatement("""
                SELECT source_id FROM sendium.multipart_member
                WHERE group_id = ? AND ordinal = ? AND source_id = original_source
                """)) {
            statement.setObject(1, group);
            statement.setInt(2, ordinal);
            try (var row = statement.executeQuery()) {
                if (row.next()) {
                    original = new SourceId(row.getObject(1, UUID.class));
                }
            }
        }
        var membership = new MultipartMembership(accepted.source(), group, key, ordinal, deadline, order, original);
        pending.insertSource(connection, new PendingSourceRecord(accepted.source(), accepted.disposition(), accepted.message(), membership));
        try (var statement = connection.prepareStatement("""
                INSERT INTO sendium.multipart_member (source_id, group_id, ordinal, original_source) VALUES (?, ?, ?, ?)
                """)) {
            statement.setObject(1, accepted.source().value());
            statement.setObject(2, group);
            statement.setInt(3, ordinal);
            statement.setObject(4, original.value());
            statement.executeUpdate();
        }
        try (var statement = connection.prepareStatement("""
                UPDATE sendium.multipart_group SET closed = TRUE, due_seconds = ?, due_nanos = ?
                WHERE group_id = ? AND total = (
                    SELECT count(*) FROM sendium.multipart_member
                    WHERE group_id = ? AND source_id = original_source)
                """)) {
            statement.setLong(1, now.getEpochSecond());
            statement.setInt(2, now.getNano());
            statement.setObject(3, group);
            statement.setObject(4, group);
            statement.executeUpdate();
        }
        return membership;
    }

    Optional<MultipartMembership> find(Connection connection, SourceId source) throws SQLException {
        try (var statement = connection.prepareStatement(MEMBERSHIP_SQL + " WHERE m.source_id = ?")) {
            statement.setObject(1, source.value());
            try (var row = statement.executeQuery()) {
                return row.next() ? Optional.of(membership(row)) : Optional.empty();
            }
        }
    }

    List<SourceId> sources(Connection connection, UUID group) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT m.source_id FROM sendium.multipart_member m
                JOIN sendium.message_source s USING (source_id)
                WHERE m.group_id = ? ORDER BY s.source_msb, s.source_lsb
                """)) {
            statement.setObject(1, group);
            var result = new ArrayList<SourceId>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(new SourceId(rows.getObject(1, UUID.class)));
                }
            }
            return List.copyOf(result);
        }
    }

    List<UUID> due(Connection connection, Instant now, int limit) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT group_id FROM sendium.multipart_group
                WHERE due_seconds IS NOT NULL AND (due_seconds, due_nanos) <= (?, ?)
                ORDER BY due_seconds, due_nanos, group_order LIMIT ?
                """)) {
            statement.setLong(1, now.getEpochSecond());
            statement.setInt(2, now.getNano());
            statement.setInt(3, limit);
            var result = new ArrayList<UUID>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(rows.getObject(1, UUID.class));
                }
            }
            return List.copyOf(result);
        }
    }

    Optional<Group> group(Connection connection, UUID group) throws SQLException {
        var originals = new ArrayList<SourceId>();
        MultipartMembership identity = null;
        boolean scheduled = false;
        try (var statement = connection.prepareStatement(MEMBERSHIP_SQL + """
                 WHERE m.group_id = ? AND m.source_id = m.original_source
                    AND NOT EXISTS (SELECT 1 FROM sendium.message_execution_source e WHERE e.source_id = m.source_id)
                 ORDER BY m.ordinal
                """)) {
            statement.setObject(1, group);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    identity = membership(rows);
                    originals.add(identity.source());
                    scheduled = rows.getObject("due_seconds") != null;
                }
            }
        }
        if (identity == null) {
            schedule(connection, group, null);
            return Optional.empty();
        }
        return Optional.of(new Group(identity, originals, scheduled));
    }

    void schedule(Connection connection, UUID group, Instant due) throws SQLException {
        try (var statement = connection.prepareStatement(
                "UPDATE sendium.multipart_group SET due_seconds = ?, due_nanos = ? WHERE group_id = ?")) {
            statement.setObject(1, due == null ? null : due.getEpochSecond());
            statement.setObject(2, due == null ? null : due.getNano());
            statement.setObject(3, group);
            statement.executeUpdate();
        }
    }

    void publish(Connection connection, Set<SourceId> requested) throws SQLException {
        if (requested.isEmpty()) {
            throw new IllegalArgumentException("pendingPublication|error|reason:emptySources");
        }
        var originals = new TreeMap<Integer, SourceId>();
        MultipartMembership identity = null;
        int bound = 0;
        UUID existing = null;
        for (SourceId source : requested) {
            UUID owner = owner(connection, source);
            if (owner != null) {
                bound++;
                if (existing != null && !existing.equals(owner)) {
                    throw conflict();
                }
                existing = owner;
            }
            var record = pending.findRecord(connection, source).orElseThrow(PostgresqlMultipartStore::conflict);
            if (record.disposition() != PendingSourceRecord.Disposition.HELD) {
                throw conflict();
            }
            var member = record.multipart();
            if (member == null) {
                if (requested.size() != 1) {
                    throw conflict();
                }
                originals.put(1, source);
            } else {
                if (identity != null && !sameGroup(identity, member)) {
                    throw conflict();
                }
                identity = member;
                originals.put(member.ordinal(), member.originalSource());
            }
        }
        if (bound != 0) {
            if (bound == requested.size()) {
                return;
            }
            throw conflict();
        }
        if (!requested.containsAll(originals.values()) ||
                (identity != null && originals.size() > 1 && originals.size() != identity.key().total())) {
            throw conflict();
        }
        var ordered = List.copyOf(originals.values());
        boolean assembled = identity != null && ordered.size() == identity.key().total();
        StandardMessage message = pending.findRecord(connection, ordered.getFirst()).orElseThrow(PostgresqlMultipartStore::conflict)
                .message().restore();
        UUID execution = UUID.randomUUID();
        var array = connection.createArrayOf("uuid", ordered.stream().map(SourceId::value).toArray(UUID[]::new));
        try {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO sendium.message_execution
                        (selection_id, priority, eligible_at, original_sources, assembled) VALUES (?, ?, ?, ?, ?)
                    """)) {
                statement.setObject(1, execution);
                statement.setInt(2, message.priority);
                statement.setObject(3, pending.eligibility(message));
                statement.setArray(4, array);
                statement.setBoolean(5, assembled);
                statement.executeUpdate();
            }
            if (identity == null) {
                try (var statement = connection.prepareStatement(
                        "INSERT INTO sendium.message_execution_source (selection_id, source_id) VALUES (?, ?)")) {
                    statement.setObject(1, execution);
                    statement.setObject(2, ordered.getFirst().value());
                    statement.executeUpdate();
                }
            } else {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO sendium.message_execution_source (selection_id, source_id)
                        SELECT ?, source_id FROM sendium.multipart_member WHERE group_id = ? AND original_source = ANY (?)
                        """)) {
                    statement.setObject(1, execution);
                    statement.setObject(2, identity.groupId());
                    statement.setArray(3, array);
                    statement.executeUpdate();
                }
                try (var statement = connection.prepareStatement(
                        "UPDATE sendium.multipart_group SET closed = TRUE WHERE group_id = ?")) {
                    statement.setObject(1, identity.groupId());
                    statement.executeUpdate();
                }
            }
        } finally {
            array.free();
        }
    }

    StandardMessage prepare(Connection connection, List<SourceId> originals, boolean assembled) throws SQLException {
        var parts = originalParts(connection, originals, assembled);
        return assembled ? PendingMultipartRecovery.assemble(parts) : parts.getFirst();
    }

    private List<StandardMessage> originalParts(Connection connection, List<SourceId> originals, boolean assembled) throws SQLException {
        var parts = new ArrayList<StandardMessage>();
        MultipartMembership identity = null;
        for (SourceId source : originals) {
            var record = pending.findRecord(connection, source).orElseThrow(PostgresqlMultipartStore::corrupt);
            if (record.disposition() != PendingSourceRecord.Disposition.HELD) {
                throw corrupt();
            }
            MultipartMembership member = record.multipart();
            if (member != null) {
                if (member.duplicate() || (identity != null && !sameGroup(identity, member)) ||
                        (assembled && member.ordinal() != parts.size() + 1)) {
                    throw corrupt();
                }
                identity = member;
            } else if (assembled || originals.size() != 1) {
                throw corrupt();
            }
            parts.add(record.message().restore());
        }
        if (parts.isEmpty() || (assembled && identity == null) ||
                (identity != null && assembled != (originals.size() == identity.key().total()))) {
            throw corrupt();
        }
        return parts;
    }

    void validateRecord(Connection connection, PendingSourceRecord record) throws SQLException {
        var actual = find(connection, record.source());
        if (!actual.equals(Optional.ofNullable(record.multipart()))) {
            throw corrupt();
        }
    }

    void validate(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT 1 FROM sendium.multipart_member m
                JOIN sendium.multipart_member o ON o.source_id = m.original_source
                JOIN sendium.multipart_group g ON g.group_id = m.group_id
                LEFT JOIN sendium.message_execution_source me ON me.source_id = m.source_id
                LEFT JOIN sendium.message_execution_source oe ON oe.source_id = o.source_id
                WHERE o.original_source <> o.source_id OR m.ordinal > g.total
                    OR me.selection_id IS DISTINCT FROM oe.selection_id
                    OR (me.selection_id IS NOT NULL AND NOT g.closed)
                UNION ALL
                SELECT 1 FROM sendium.multipart_group g WHERE NOT EXISTS (
                    SELECT 1 FROM sendium.multipart_member m WHERE m.group_id = g.group_id)
                    OR (NOT g.closed AND g.total = (
                        SELECT count(*) FROM sendium.multipart_member m
                        WHERE m.group_id = g.group_id AND m.source_id = m.original_source))
                LIMIT 1
                """);
             var rows = statement.executeQuery()) {
            if (rows.next()) {
                throw corrupt();
            }
        }
        try (var statement = connection.prepareStatement("""
                SELECT e.selection_id, e.original_sources, e.assembled, e.priority, m.source_id
                FROM sendium.message_execution e JOIN sendium.message_execution_source m USING (selection_id)
                WHERE e.original_sources IS NOT NULL AND e.status <> 'SOURCES_REMOVED' ORDER BY e.selection_id
                """)) {
            statement.setFetchSize(100);
            UUID previous = null;
            List<SourceId> originals = List.of();
            UUID group = null;
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    UUID execution = rows.getObject("selection_id", UUID.class);
                    if (!execution.equals(previous)) {
                        originals = originals(rows);
                        var message = originalParts(connection, originals, rows.getBoolean("assembled")).getFirst();
                        if (message.priority != rows.getInt("priority")) {
                            throw corrupt();
                        }
                        group = find(connection, originals.getFirst()).map(MultipartMembership::groupId).orElse(null);
                        for (SourceId original : originals) {
                            if (!execution.equals(owner(connection, original))) {
                                throw corrupt();
                            }
                        }
                        previous = execution;
                    }
                    SourceId source = new SourceId(rows.getObject("source_id", UUID.class));
                    var member = find(connection, source);
                    if (group == null ? !originals.equals(List.of(source)) :
                            member.isEmpty() || !group.equals(member.orElseThrow().groupId()) ||
                                    !originals.contains(member.orElseThrow().originalSource())) {
                        throw corrupt();
                    }
                }
            }
        }
    }

    void beforeComplete(Connection connection, java.sql.Array ids) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT 1 FROM sendium.multipart_member
                WHERE original_source = ANY (?) AND NOT (source_id = ANY (?)) LIMIT 1
                """)) {
            statement.setArray(1, ids);
            statement.setArray(2, ids);
            try (var row = statement.executeQuery()) {
                if (row.next()) {
                    throw new OutboundStorageException(PENDING, INVALID_TRANSITION,
                            "pendingComplete|error|reason:incompleteOriginalSources");
                }
            }
        }
        try (var statement = connection.prepareStatement("""
                UPDATE sendium.multipart_group SET closed = TRUE
                WHERE group_id IN (SELECT group_id FROM sendium.multipart_member WHERE source_id = ANY (?))
                """)) {
            statement.setArray(1, ids);
            statement.executeUpdate();
        }
    }

    void afterComplete(Connection connection, Set<UUID> groups) throws SQLException {
        for (UUID group : groups) {
            try (var statement = connection.prepareStatement("""
                    DELETE FROM sendium.multipart_group g WHERE group_id = ? AND NOT EXISTS (
                        SELECT 1 FROM sendium.multipart_member m WHERE m.group_id = g.group_id)
                    """)) {
                statement.setObject(1, group);
                statement.executeUpdate();
            }
        }
    }

    static List<SourceId> originals(ResultSet row) throws SQLException {
        var array = row.getArray("original_sources");
        if (array == null) {
            return List.of();
        }
        try {
            var result = java.util.Arrays.stream((UUID[]) array.getArray()).map(SourceId::new).toList();
            if (result.isEmpty() || result.size() > 255 || new HashSet<>(result).size() != result.size()) {
                throw corrupt();
            }
            return result;
        } finally {
            array.free();
        }
    }

    private static UUID owner(Connection connection, SourceId source) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT selection_id FROM sendium.message_execution_source WHERE source_id = ?")) {
            statement.setObject(1, source.value());
            try (var row = statement.executeQuery()) {
                return row.next() ? row.getObject(1, UUID.class) : null;
            }
        }
    }

    private static MultipartMembership membership(ResultSet row) throws SQLException {
        try {
            var key = new MultipartKey(row.getString("account_id"), row.getString("system_id"), row.getString("sender"),
                    row.getString("recipient"), row.getInt("reference_bits"), row.getInt("reference"),
                    row.getInt("total"), row.getString("normalized_udh"));
            if (!java.util.Arrays.equals(hash(key), row.getBytes("key_hash"))) {
                throw corrupt();
            }
            return new MultipartMembership(new SourceId(row.getObject("source_id", UUID.class)),
                    row.getObject("group_id", UUID.class), key, row.getInt("ordinal"), instant(row, "deadline"),
                    row.getLong("group_order"), new SourceId(row.getObject("original_source", UUID.class)));
        } catch (IllegalArgumentException | DateTimeException failure) {
            throw corrupt();
        }
    }

    private static Instant instant(ResultSet row, String prefix) throws SQLException {
        return Instant.ofEpochSecond(row.getLong(prefix + "_seconds"), row.getInt(prefix + "_nanos"));
    }

    private static byte[] hash(MultipartKey key) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String value : new String[]{key.accountId(), key.systemId(), key.sender(), key.recipient(),
                    Integer.toString(key.referenceBits()), Integer.toString(key.reference()), Integer.toString(key.total()),
                    key.normalizedUdh()}) {
                byte[] bytes = value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(value == null ? -1 : bytes.length).array());
                digest.update(bytes);
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("pendingMultipart|error|reason:sha256Unavailable", impossible);
        }
    }

    private static boolean sameGroup(MultipartMembership left, MultipartMembership right) {
        return left.groupId().equals(right.groupId()) && left.key().equals(right.key()) &&
                left.deadline().equals(right.deadline()) && left.groupOrder() == right.groupOrder();
    }

    private static OutboundStorageException conflict() {
        return new OutboundStorageException(PENDING, INVALID_TRANSITION, "pendingPublication|error|reason:conflictingSourceBinding");
    }

    private static OutboundStorageException corrupt() {
        return new OutboundStorageException(PENDING, UNAVAILABLE, "pendingMultipartRecovery|error|reason:inconsistentOwnership");
    }
}
