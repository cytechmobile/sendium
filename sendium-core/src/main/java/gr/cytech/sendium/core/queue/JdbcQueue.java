package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.util.ApplicationLog;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

abstract class JdbcQueue extends Queue<StandardMessage> {
    private static final long POLL_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    final DataSource dataSource;
    final String table;
    private final Object storageIdentity;
    private final String insertSql;
    private final QueueMessageCodec codec = new QueueMessageCodec();
    private volatile boolean priorities;

    JdbcQueue(DataSource dataSource, String table, boolean priorities, Object storageIdentity, String payloadParameter) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.table = table;
        this.priorities = priorities;
        this.storageIdentity = storageIdentity;
        this.insertSql = "INSERT INTO " + table + " (priority, payload) VALUES (?, " + payloadParameter + ")";
    }

    abstract String rowLockClause();

    @Override
    public boolean offer(StandardMessage message) {
        return insert(message, 0);
    }

    @Override
    public void enqueue(StandardMessage message) {
        if (message != null) {
            offer(message);
        }
    }

    @Override
    public boolean enqueue(StandardMessage message, long timeoutMillis) {
        if (timeoutMillis <= 0 || timeoutMillis > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(ApplicationLog.format("enqueueQueueWork", ApplicationLog.Status.ERROR,
                    ApplicationLog.field("reason", "invalidTimeout")));
        }
        return !Thread.currentThread().isInterrupted() && insert(message, timeoutMillis);
    }

    private boolean insert(StandardMessage message, long timeoutMillis) {
        long start = System.nanoTime();
        var payload = codec.encode(Objects.requireNonNull(message));
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(insertSql)) {
            if (timeoutMillis > 0) {
                long remainingMillis = timeoutMillis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                if (remainingMillis <= 0 || Thread.currentThread().isInterrupted()) {
                    return false;
                }
                configureEnqueueTimeout(statement, (int) remainingMillis);
            }
            statement.setInt(1, message.priority);
            statement.setString(2, payload);
            return statement.executeUpdate() == 1;
        } catch (SQLException failure) {
            if (timeoutMillis > 0 && enqueueTimedOut(failure)) {
                return false;
            }
            throw storageFailure(timeoutMillis > 0 ? "enqueueQueueWork" : "offerQueueWork", failure);
        }
    }

    void configureEnqueueTimeout(PreparedStatement statement, int millis) throws SQLException {
        statement.setQueryTimeout((int) Math.ceilDiv((long) millis, 1_000));
    }

    boolean enqueueTimedOut(SQLException failure) {
        return failure instanceof SQLTimeoutException || "57014".equals(failure.getSQLState());
    }

    boolean insertBatch(List<StandardMessage> messages, long timeoutMillis) {
        long start = System.nanoTime();
        var payloads = messages.stream().map(codec::encode).toList();
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(insertSql)) {
            long remainingMillis = timeoutMillis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            if (remainingMillis <= 0 || Thread.currentThread().isInterrupted()) {
                return false;
            }
            connection.setAutoCommit(false);
            boolean committing = false;
            try {
                configureEnqueueTimeout(statement, (int) remainingMillis);
                for (int index = 0; index < messages.size(); index++) {
                    statement.setInt(1, messages.get(index).priority);
                    statement.setString(2, payloads.get(index));
                    statement.addBatch();
                }
                int[] results = statement.executeBatch();
                if (results.length != messages.size()) {
                    connection.rollback();
                    return false;
                }
                for (int result : results) {
                    if (result != 1 && result != Statement.SUCCESS_NO_INFO) {
                        connection.rollback();
                        return false;
                    }
                }
                committing = true;
                connection.commit();
                return true;
            } catch (SQLException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    throw storageFailure("enqueueQueueBatch", failure);
                }
                if (!committing && enqueueTimedOut(failure)) {
                    return false;
                }
                throw failure;
            }
        } catch (SQLException failure) {
            throw storageFailure("enqueueQueueBatch", failure);
        }
    }

    @Override
    public StandardMessage poll() {
        var messages = removeBatch(1);
        return messages.isEmpty() ? null : messages.getFirst();
    }

    private List<StandardMessage> removeBatch(int max) {
        boolean prioritize = priorities;
        String order = prioritize ? "priority DESC, id" : "id";
        String sql = """
                DELETE FROM %s WHERE id IN (
                    SELECT id FROM %s ORDER BY %s LIMIT ? %s
                ) RETURNING id, priority, payload
                """.formatted(table, table, order, rowLockClause());
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                var messages = new ArrayList<Removed>();
                try (var statement = connection.prepareStatement(sql)) {
                    statement.setInt(1, max);
                    try (var rows = statement.executeQuery()) {
                        while (rows.next()) {
                            messages.add(new Removed(rows.getLong(1), rows.getInt(2), decode(rows.getString(3))));
                        }
                    }
                }
                Comparator<Removed> byId = Comparator.comparingLong(Removed::id);
                messages.sort(prioritize ? Comparator.comparingInt(Removed::priority).reversed().thenComparing(byId) : byId);
                var ordered = messages.stream().map(Removed::message).toList();
                connection.commit();
                return ordered;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        } catch (SQLException failure) {
            throw storageFailure("pollQueueWork", failure);
        }
    }

    private StandardMessage decode(String payload) {
        try {
            return codec.decode(payload);
        } catch (RuntimeException failure) {
            // WHY: JSON parser diagnostics can include excerpts from the stored message.
            throw new IllegalStateException("pollQueueWork|error|reason:invalidPayload|failureType:" +
                    failure.getClass().getSimpleName());
        }
    }

    @Override
    public StandardMessage dequeue() throws InterruptedException {
        while (true) {
            StandardMessage message = dequeue(200);
            if (message != null) {
                return message;
            }
        }
    }

    @Override
    public StandardMessage dequeue(long timeoutInMillis) throws InterruptedException {
        long start = System.nanoTime();
        long timeout = TimeUnit.MILLISECONDS.toNanos(timeoutInMillis);
        do {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            StandardMessage message = poll();
            if (message != null) {
                return message;
            }
            long remaining = timeout - (System.nanoTime() - start);
            if (remaining <= 0) {
                return null;
            }
            TimeUnit.NANOSECONDS.sleep(Math.min(remaining, POLL_INTERVAL_NANOS));
        } while (System.nanoTime() - start < timeout);
        return null;
    }

    @Override
    public boolean isEmpty() {
        return count("SELECT CASE WHEN EXISTS (SELECT 1 FROM " + table + ") THEN 1 ELSE 0 END") == 0;
    }

    @Override
    public int size() {
        return count("SELECT count(*) FROM " + table);
    }

    private int count(String sql) {
        try (var connection = dataSource.getConnection();
             var statement = connection.createStatement();
             var rows = statement.executeQuery(sql)) {
            rows.next();
            return (int) Math.min(Integer.MAX_VALUE, rows.getLong(1));
        } catch (SQLException failure) {
            throw storageFailure("inspectQueue", failure);
        }
    }

    @Override
    public boolean setHonourPriorities(boolean value) {
        boolean changed = priorities != value;
        priorities = value;
        return changed;
    }

    @Override
    public boolean addAll(Collection<StandardMessage> messages) {
        boolean changed = false;
        for (StandardMessage message : messages) {
            changed |= offer(message);
        }
        return changed;
    }

    @Override
    public int drainTo(Collection<StandardMessage> destination, int max) {
        Objects.requireNonNull(destination);
        if (max <= 0) {
            return 0;
        }
        var messages = removeBatch(max);
        destination.addAll(messages);
        return messages.size();
    }

    @Override
    public int drainTo(Queue<StandardMessage> destination, int max) {
        if (destination instanceof JdbcQueue queue && storageIdentity.equals(queue.storageIdentity) && queue.table.equals(table)) {
            return 0;
        }
        var messages = new ArrayList<StandardMessage>();
        drainTo(messages, max);
        destination.addAll(messages);
        return messages.size();
    }

    @Override
    public BlockingQueue<StandardMessage> getInternalQueue() {
        throw new UnsupportedOperationException("inspectQueue|error|reason:noInMemoryBacking");
    }

    @Override
    public String toString() {
        return table;
    }

    static IllegalStateException storageFailure(String operation, SQLException failure) {
        // WHY: Driver diagnostics may contain column values. Keep the SQL state but omit payload details.
        return new IllegalStateException(operation + "|error|sqlState:" + failure.getSQLState());
    }

    private record Removed(long id, int priority, StandardMessage message) {
    }
}
