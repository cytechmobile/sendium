package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.StandardMessage;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Persistent, destructive queue for standalone Sendium work. */
public final class PostgresqlQueue extends Queue<StandardMessage> {
    private static final String SCHEMA = "sendium_outbound.";
    private static final String ACCEPTED = "accepted_queue";
    private static final Pattern WORKER_TABLE_PREFIX = Pattern.compile("[a-z_][a-z0-9_]{0,56}");
    private static final long POLL_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private final DataSource dataSource;
    private final String table;
    private final QueueMessageCodec codec = new QueueMessageCodec();
    private volatile boolean priorities;

    private PostgresqlQueue(DataSource dataSource, String table, boolean priorities) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.table = SCHEMA + table;
        this.priorities = priorities;
    }

    public static PostgresqlQueue accepted(DataSource dataSource) {
        return new PostgresqlQueue(dataSource, ACCEPTED, false);
    }

    public static PostgresqlQueue worker(DataSource dataSource, String instance, boolean priorities) {
        if (!WORKER_TABLE_PREFIX.matcher(instance).matches() || "accepted".equals(instance)) {
            throw new IllegalArgumentException("queueConfiguration|error|reason:invalidWorkerTableName");
        }
        var queue = new PostgresqlQueue(dataSource, instance + "_queue", priorities);
        queue.prepareWorkerTable();
        return queue;
    }

    private void prepareWorkerTable() {
        try (var connection = dataSource.getConnection();
             var statement = connection.createStatement()) {
            // Check first so a runtime role can open an existing, pre-provisioned table.
            boolean exists;
            try (var result = statement.executeQuery("SELECT to_regclass('" + table + "') IS NOT NULL")) {
                exists = result.next() && result.getBoolean(1);
            }
            if (!exists) {
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + table +
                        " (LIKE " + SCHEMA + ACCEPTED + " INCLUDING ALL)");
            }
            statement.executeQuery("SELECT id, priority, payload FROM " + table + " LIMIT 0").close();
        } catch (SQLException failure) {
            throw storageFailure("prepareWorkerQueue", failure);
        }
    }

    @Override
    public boolean offer(StandardMessage message) {
        var payload = codec.encode(Objects.requireNonNull(message));
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement("INSERT INTO " + table + " (priority, payload) VALUES (?, ?::jsonb)")) {
            statement.setInt(1, message.priority);
            statement.setString(2, payload);
            return statement.executeUpdate() == 1;
        } catch (SQLException failure) {
            throw storageFailure("offerQueueWork", failure);
        }
    }

    @Override
    public StandardMessage poll() {
        var messages = removeBatch(1);
        return messages.isEmpty() ? null : messages.getFirst();
    }

    private List<StandardMessage> removeBatch(int max) {
        String order = priorities ? "priority DESC, id" : "id";
        String sql = """
                WITH removed AS (
                    DELETE FROM %s WHERE id IN (
                        SELECT id FROM %s ORDER BY %s LIMIT ? FOR UPDATE SKIP LOCKED
                    ) RETURNING id, priority, payload
                )
                SELECT payload FROM removed ORDER BY %s
                """.formatted(table, table, order, order);
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                var messages = new ArrayList<StandardMessage>();
                try (var statement = connection.prepareStatement(sql)) {
                    statement.setInt(1, max);
                    try (var rows = statement.executeQuery()) {
                        while (rows.next()) {
                            messages.add(decode(rows.getString(1)));
                        }
                    }
                }
                connection.commit();
                return messages;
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
            // JSON parser diagnostics can include excerpts from the stored message.
            throw new IllegalStateException("pollQueueWork|error|reason:invalidPayload|failureType:" +
                    failure.getClass().getSimpleName());
        }
    }

    @Override
    public void enqueue(StandardMessage message) {
        if (message != null) {
            offer(message);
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
        if (destination instanceof PostgresqlQueue queue && queue.dataSource == dataSource && queue.table.equals(table)) {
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

    private static IllegalStateException storageFailure(String operation, SQLException failure) {
        // Driver diagnostics may contain column values. Keep the SQL state but omit payload details.
        return new IllegalStateException(operation + "|error|sqlState:" + failure.getSQLState());
    }
}
