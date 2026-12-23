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
import java.util.HashMap;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class PostgresqlProviderCorrelationMap extends JdbcProviderCorrelationMap implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(PostgresqlProviderCorrelationMap.class);
    private static final int MAX_PENDING_WRITES = 500;
    private final HashMap<Key, CompletableFuture<Void>> pending = new HashMap<>();
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(MAX_PENDING_WRITES), Thread.ofPlatform().daemon().name("provider-correlation-writer").factory());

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
                writer.execute(() -> write(key, correlation, result));
            } catch (RejectedExecutionException failure) {
                return CompletableFuture.failedStage(new RejectedExecutionException(ApplicationLog.format(
                        "providerCorrelation", ApplicationLog.Status.ERROR, ApplicationLog.field("action", "put"),
                        ApplicationLog.field("reason", "writerRejected"))));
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
            write.join();
        }
        return super.find(key);
    }

    private void write(Key key, Correlation correlation, CompletableFuture<Void> result) {
        try {
            put(key, correlation);
            result.complete(null);
        } catch (RuntimeException failure) {
            result.completeExceptionally(failure);
        } finally {
            synchronized (pending) {
                pending.remove(key, result);
            }
        }
    }

    @Override
    public void close() {
        writer.shutdown();
        try {
            while (!writer.awaitTermination(5, TimeUnit.SECONDS)) {
                ApplicationLog.write(logger.atWarn(), "providerCorrelation", () -> "waiting",
                        ApplicationLog.field("reason", "writerShutdown"));
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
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
}
