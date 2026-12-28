package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.util.ApplicationLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class PostgresqlProviderCorrelationMap extends JdbcProviderCorrelationMap implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(PostgresqlProviderCorrelationMap.class);
    private static final int WRITE_BATCH_SIZE = 50;
    private static final long INITIAL_RETRY_MILLIS = 200;
    private static final long MAX_RETRY_MILLIS = 5_000;
    private final HashMap<Key, CompletableFuture<Void>> pending = new HashMap<>();
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(), Thread.ofPlatform().daemon().name("provider-correlation-writer").factory());
    private volatile boolean aborting;

    public PostgresqlProviderCorrelationMap(DataSource dataSource) {
        this(dataSource, Clock.systemUTC());
    }

    PostgresqlProviderCorrelationMap(DataSource dataSource, Clock clock) {
        super(dataSource, clock, "sendium_outbound.provider_correlation", "?::uuid", "?::jsonb");
    }

    public CompletionStage<Void> putAsync(Key key, Correlation correlation) {
        var result = new CompletableFuture<Void>();
        synchronized (pending) {
            try {
                writer.execute(new PendingWrite(key, correlation, result));
            } catch (RejectedExecutionException failure) {
                return CompletableFuture.failedStage(new RejectedExecutionException(ApplicationLog.format(
                        "providerCorrelation", ApplicationLog.Status.ERROR, ApplicationLog.field("action", "put"),
                        ApplicationLog.field("reason", "writerStopped"))));
            }
            pending.put(key, result);
        }
        return result.minimalCompletionStage();
    }

    @Override
    public Optional<Correlation> find(Key key) {
        CompletableFuture<Void> write;
        synchronized (pending) {
            write = pending.get(key);
        }
        if (write != null) {
            try {
                write.get();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw writerStopped();
            } catch (ExecutionException failure) {
                throw new CompletionException(failure.getCause());
            }
        }
        return super.find(key);
    }

    private void writeBatch(List<PendingWrite> batch) {
        try {
            var mappings = batch.stream().map(write -> Map.entry(write.key, write.correlation)).toList();
            retryWrite(() -> putBatch(mappings));
        } catch (StorageFailure rejectedRow) {
            // WHY: A rejected row should not lose unrelated mappings from a rolled-back batch.
            batch.forEach(this::writeOne);
            return;
        } catch (RuntimeException failure) {
            batch.forEach(write -> complete(write, failure));
            return;
        }
        batch.forEach(write -> complete(write, null));
    }

    private void writeOne(PendingWrite write) {
        try {
            retryWrite(() -> put(write.key, write.correlation));
            complete(write, null);
        } catch (RuntimeException failure) {
            complete(write, failure);
        }
    }

    private void retryWrite(Runnable action) {
        long delay = INITIAL_RETRY_MILLIS;
        while (!aborting && !Thread.currentThread().isInterrupted()) {
            try {
                action.run();
                return;
            } catch (StorageFailure failure) {
                if (failure.isRowFailure()) {
                    throw failure;
                }
                ApplicationLog.write(logger.atWarn(), "providerCorrelation", () -> "retrying",
                        ApplicationLog.field("action", "put"), ApplicationLog.field("sqlState", String.valueOf(failure.sqlState())),
                        ApplicationLog.field("delayMillis", delay));
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw writerStopped();
                }
                delay = Math.min(delay * 2, MAX_RETRY_MILLIS);
            }
        }
        throw writerStopped();
    }

    private static IllegalStateException writerStopped() {
        return new IllegalStateException(ApplicationLog.format("providerCorrelation", ApplicationLog.Status.ERROR,
                ApplicationLog.field("reason", "writerStopped")));
    }

    private void complete(PendingWrite write, RuntimeException failure) {
        if (failure == null) {
            write.result.complete(null);
        } else {
            write.result.completeExceptionally(failure);
        }
        synchronized (pending) {
            pending.remove(write.key, write.result);
        }
    }

    @Override
    public void close() {
        writer.shutdown();
        try {
            if (writer.awaitTermination(5, TimeUnit.SECONDS)) {
                return;
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
        aborting = true;
        int pendingKeys;
        synchronized (pending) {
            pendingKeys = pending.size();
        }
        ApplicationLog.write(logger.atWarn(), "providerCorrelation", ApplicationLog.Status.ERROR,
                ApplicationLog.field("reason", "writerShutdownIncomplete"),
                ApplicationLog.field("pendingKeys", pendingKeys));
        var failure = writerStopped();
        for (Runnable abandoned : writer.shutdownNow()) {
            complete((PendingWrite) abandoned, failure);
        }
    }

    @Override
    OffsetDateTime timestamp(Instant instant) {
        return instant.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    @Override
    Instant readTimestamp(ResultSet rows, int column) throws SQLException {
        return rows.getObject(column, OffsetDateTime.class).toInstant();
    }

    private final class PendingWrite implements Runnable {
        private final Key key;
        private final Correlation correlation;
        private final CompletableFuture<Void> result;

        private PendingWrite(Key key, Correlation correlation, CompletableFuture<Void> result) {
            this.key = key;
            this.correlation = correlation;
            this.result = result;
        }

        @Override
        public void run() {
            if (writer.getQueue().isEmpty()) {
                writeOne(this);
                return;
            }
            var batch = new ArrayList<Runnable>(WRITE_BATCH_SIZE);
            batch.add(this);
            writer.getQueue().drainTo(batch, WRITE_BATCH_SIZE - 1);
            writeBatch(batch.stream().map(PendingWrite.class::cast).toList());
        }
    }
}
