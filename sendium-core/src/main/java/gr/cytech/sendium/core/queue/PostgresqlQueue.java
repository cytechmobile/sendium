package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.util.ApplicationLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;

public final class PostgresqlQueue extends PersistentQueue implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(PostgresqlQueue.class);
    private static final String SCHEMA = "sendium_outbound.";
    private static final String ACCEPTED = "accepted_queue";
    private static final int MAX_PENDING_ENQUEUES = 500;
    private static final Pattern WORKER_TABLE_PREFIX = Pattern.compile("[a-z_][a-z0-9_]{0,56}");
    private BatchWriter batchWriter;

    private PostgresqlQueue(PostgresqlStorage storage) {
        super(storage);
    }

    public static PostgresqlQueue accepted(DataSource dataSource) {
        return new PostgresqlQueue(new PostgresqlStorage(dataSource, ACCEPTED, false));
    }

    public static PostgresqlQueue worker(DataSource dataSource, String instance, boolean priorities) {
        if (!WORKER_TABLE_PREFIX.matcher(instance).matches() || "accepted".equals(instance)) {
            throw new IllegalArgumentException("queueConfiguration|error|reason:invalidWorkerTableName");
        }
        var storage = new PostgresqlStorage(dataSource, instance + "_queue", priorities);
        storage.prepareWorkerTable();
        return new PostgresqlQueue(storage);
    }

    public static PostgresqlQueue worker(DataSource dataSource, String instance, boolean priorities,
                                         Supplier<EnqueueBatchSettings> settings) {
        EnqueueBatchSettings initial = settings.get();
        var queue = worker(dataSource, instance, priorities);
        queue.batchWriter = queue.new BatchWriter(settings, initial);
        return queue;
    }

    @Override
    public boolean enqueue(StandardMessage message, long timeoutMillis) {
        return batchWriter == null ? super.enqueue(message, timeoutMillis) : batchWriter.enqueue(message, timeoutMillis);
    }

    @Override
    public void close() {
        if (batchWriter != null) {
            batchWriter.close();
        }
    }

    public record EnqueueBatchSettings(int size, int maxWaitMillis) {
        public EnqueueBatchSettings {
            if (size < 1 || size > MAX_PENDING_ENQUEUES || maxWaitMillis < 1) {
                throw new IllegalArgumentException(ApplicationLog.format("queueConfiguration", ApplicationLog.Status.ERROR,
                        ApplicationLog.field("reason", "invalidEnqueueBatchSettings"),
                        ApplicationLog.field("size", size), ApplicationLog.field("maxWaitMillis", maxWaitMillis)));
            }
        }
    }

    private static final class PostgresqlStorage extends JdbcQueue {
        private PostgresqlStorage(DataSource dataSource, String table, boolean priorities) {
            super(dataSource, SCHEMA + table, priorities, dataSource, "?::jsonb");
        }

        @Override
        String dequeueSql(String order) {
            // WHY: Re-scanning a locking subquery can select different rows and exceed the dequeue limit.
            return """
                    WITH selected AS MATERIALIZED (
                        SELECT id FROM %s ORDER BY %s LIMIT ? FOR UPDATE SKIP LOCKED
                    )
                    DELETE FROM %s WHERE id IN (SELECT id FROM selected)
                    RETURNING id, priority, payload
                    """.formatted(table, order, table);
        }

        private void prepareWorkerTable() {
            try (var connection = dataSource.getConnection();
                 var statement = connection.createStatement()) {
                // WHY: Check first so a runtime role can open an existing, pre-provisioned table.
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
    }

    private record PendingEnqueue(StandardMessage message, long queuedAt) {}

    private final class BatchWriter {
        private final ArrayBlockingQueue<PendingEnqueue> pending = new ArrayBlockingQueue<>(MAX_PENDING_ENQUEUES);
        private final ReentrantLock admission = new ReentrantLock();
        private final PendingEnqueue stop = new PendingEnqueue(null, 0);
        private final Supplier<EnqueueBatchSettings> settings;
        private final Thread thread;
        private volatile boolean closed;
        private EnqueueBatchSettings lastValid;
        private boolean invalidSettings;

        BatchWriter(Supplier<EnqueueBatchSettings> settings, EnqueueBatchSettings initial) {
            this.settings = settings;
            lastValid = initial;
            thread = Thread.ofVirtual().name("outbound-enqueue-" + storage.table).start(this::run);
        }

        boolean enqueue(StandardMessage message, long timeoutMillis) {
            if (timeoutMillis <= 0 || timeoutMillis > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(ApplicationLog.format("enqueueQueueWork", ApplicationLog.Status.ERROR,
                        ApplicationLog.field("reason", "invalidTimeout")));
            }
            long start = System.nanoTime();
            long timeout = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            try {
                if (!admission.tryLock(timeout, TimeUnit.NANOSECONDS)) {
                    return false;
                }
                try {
                    long wait = Math.max(0, timeout - (System.nanoTime() - start));
                    return !closed && pending.offer(new PendingEnqueue(Objects.requireNonNull(message), System.nanoTime()),
                            wait, TimeUnit.NANOSECONDS);
                } finally {
                    admission.unlock();
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        private void run() {
            var batch = new ArrayList<PendingEnqueue>();
            try {
                while (!closed || !pending.isEmpty()) {
                    PendingEnqueue first = pending.take();
                    if (first == stop) {
                        break;
                    }
                    EnqueueBatchSettings batchSettings = readSettings();
                    batch.add(first);
                    long flushAt = first.queuedAt() + TimeUnit.MILLISECONDS.toNanos(batchSettings.maxWaitMillis());
                    while (batch.size() < batchSettings.size()) {
                        long wait = closed ? 0 : Math.max(0, flushAt - System.nanoTime());
                        PendingEnqueue next = pending.poll(wait, TimeUnit.NANOSECONDS);
                        if (next == null || next == stop) {
                            break;
                        }
                        batch.add(next);
                    }
                    flush(batch);
                    batch.clear();
                }
            } catch (InterruptedException stopped) {
                admission.lock();
                try {
                    closed = true;
                    int unwritten = batch.size() + pending.size() - (pending.contains(stop) ? 1 : 0);
                    if (unwritten > 0) {
                        reportBatchFailure(unwritten, "interrupted");
                    }
                    pending.clear();
                } finally {
                    admission.unlock();
                    Thread.currentThread().interrupt();
                }
            }
        }

        private EnqueueBatchSettings readSettings() {
            try {
                lastValid = settings.get();
                invalidSettings = false;
            } catch (IllegalArgumentException failure) {
                if (!invalidSettings) {
                    ApplicationLog.write(logger.atWarn(), "queueConfiguration", ApplicationLog.Status.ERROR,
                            ApplicationLog.field("reason", "invalidEnqueueBatchSettings"), ApplicationLog.field("queue", storage.table));
                    invalidSettings = true;
                }
            }
            return lastValid;
        }

        private void flush(List<PendingEnqueue> batch) {
            try {
                if (!storage.insertBatch(batch.stream().map(PendingEnqueue::message).toList(), DEFAULT_ENQUEUE_TIMEOUT_MILLIS)) {
                    reportBatchFailure(batch.size(), "writeRejected");
                }
            } catch (RuntimeException failure) {
                reportBatchFailure(batch.size(), failure.getClass().getSimpleName());
            }
        }

        private void reportBatchFailure(int items, String reason) {
            ApplicationLog.write(logger.atWarn(), "flushQueueBatch", ApplicationLog.Status.ERROR,
                    ApplicationLog.field("queue", storage.table), ApplicationLog.field("items", items), ApplicationLog.field("reason", reason));
        }

        void close() {
            admission.lock();
            try {
                if (!closed) {
                    closed = true;
                    // WHY: A full buffer means the writer is not waiting in take(); it drains and exits once closed.
                    pending.offer(stop);
                }
            } finally {
                admission.unlock();
            }
            try {
                if (!thread.join(Duration.ofMillis(DEFAULT_ENQUEUE_TIMEOUT_MILLIS))) {
                    throw new IllegalStateException(ApplicationLog.format("closeQueue", ApplicationLog.Status.ERROR,
                            ApplicationLog.field("reason", "pendingEnqueues"), ApplicationLog.field("queue", storage.table)));
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ApplicationLog.format("closeQueue", ApplicationLog.Status.ERROR,
                        ApplicationLog.field("reason", "interrupted"), ApplicationLog.field("queue", storage.table)), stopped);
            }
        }
    }
}
