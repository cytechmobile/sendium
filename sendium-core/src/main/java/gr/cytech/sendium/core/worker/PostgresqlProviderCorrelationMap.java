package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.DlrReturnMetadata.DeliveryChannel;
import gr.cytech.sendium.core.message.DlrReturnMetadata.HttpCallbackFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** PostgreSQL implementation of the standalone provider correlation map. */
public final class PostgresqlProviderCorrelationMap implements ProviderCorrelationMap {
    private static final Logger logger = LoggerFactory.getLogger(PostgresqlProviderCorrelationMap.class);
    private static final Duration CLEANUP_INTERVAL = Duration.ofHours(1);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PUT = """
            INSERT INTO sendium_outbound.provider_correlation
                (provider_name, provider_message_id, source_id, accepted_at, return_metadata)
            VALUES (?, ?, ?, ?, ?::jsonb)
            ON CONFLICT (provider_name, provider_message_id) DO UPDATE SET
                source_id = EXCLUDED.source_id, accepted_at = EXCLUDED.accepted_at,
                return_metadata = EXCLUDED.return_metadata
            """;
    private static final String FIND = """
            SELECT source_id, return_metadata, accepted_at FROM sendium_outbound.provider_correlation
            WHERE provider_name = ? AND provider_message_id = ? AND accepted_at > ?
            """;
    private static final String REMOVE = """
            DELETE FROM sendium_outbound.provider_correlation
            WHERE provider_name = ? AND provider_message_id = ?
                AND source_id = ? AND accepted_at = ? AND return_metadata = ?::jsonb
            """;
    private static final String EXPIRE = """
            DELETE FROM sendium_outbound.provider_correlation WHERE accepted_at <= ?
            """;

    private final DataSource dataSource;
    private final Clock clock;
    private final AtomicReference<Instant> nextCleanup = new AtomicReference<>(Instant.MIN);

    public PostgresqlProviderCorrelationMap(DataSource dataSource) {
        this(dataSource, Clock.systemUTC());
    }

    PostgresqlProviderCorrelationMap(DataSource dataSource, Clock clock) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public void put(Key key, Correlation correlation) {
        Instant now = clock.instant();
        evictExpired(now);
        if (!correlation.acceptedAt().truncatedTo(ChronoUnit.MICROS).isAfter(now.minus(RETENTION))) {
            return;
        }
        write(PUT, key, correlation, "put");
    }

    @Override
    public Optional<Correlation> find(Key key) {
        Instant now = clock.instant();
        evictExpired(now);
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(FIND)) {
            bindKey(statement, key);
            statement.setObject(3, timestamp(now.minus(RETENTION)));
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Correlation(rows.getObject(1, UUID.class).toString(),
                        decode(rows.getString(2)), rows.getObject(3, OffsetDateTime.class).toInstant()));
            }
        } catch (SQLException failure) {
            throw storageFailure("find", failure);
        }
    }

    @Override
    public void remove(Key key, Correlation correlation) {
        write(REMOVE, key, correlation, "remove");
    }

    private void write(String sql, Key key, Correlation correlation, String operation) {
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(sql)) {
            bindKey(statement, key);
            statement.setObject(3, UUID.fromString(correlation.sourceId()));
            statement.setObject(4, timestamp(correlation.acceptedAt()));
            statement.setString(5, encode(correlation.returnMetadata()));
            statement.executeUpdate();
        } catch (SQLException failure) {
            throw storageFailure(operation, failure);
        }
    }

    private void evictExpired(Instant now) {
        Instant scheduled = nextCleanup.get();
        if (now.isBefore(scheduled) || !nextCleanup.compareAndSet(scheduled, now.plus(CLEANUP_INTERVAL))) {
            return;
        }
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(EXPIRE)) {
            statement.setObject(1, timestamp(now.minus(RETENTION)));
            statement.executeUpdate();
        } catch (SQLException failure) {
            // Lookups always exclude expired entries even if physical cleanup fails.
            logger.warn("providerCorrelation|error|action:expire|sqlState:{}", failure.getSQLState());
        }
    }

    private static void bindKey(PreparedStatement statement, Key key) throws SQLException {
        statement.setString(1, key.providerName());
        statement.setString(2, key.providerMessageId());
    }

    private static OffsetDateTime timestamp(Instant instant) {
        return instant.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    private static String encode(DlrReturnMetadata metadata) {
        var value = JSON.createObjectNode();
        value.put("channel", metadata.channel().name());
        value.put("accountId", metadata.accountId());
        value.put("systemId", metadata.systemId());
        value.put("sourceAddress", metadata.sourceAddress());
        value.put("destinationAddress", metadata.destinationAddress());
        value.put("forwardDlrUrl", metadata.forwardDlrUrl());
        value.put("dlrMask", metadata.dlrMask());
        value.put("httpCallbackFormat", metadata.httpCallbackFormat().name());
        return JSON.writeValueAsString(value);
    }

    private static DlrReturnMetadata decode(String json) {
        try {
            var value = JSON.readTree(json);
            return new DlrReturnMetadata(DeliveryChannel.valueOf(value.required("channel").asString()),
                    value.required("accountId").asString(null), value.required("systemId").asString(null),
                    value.required("sourceAddress").asString(null), value.required("destinationAddress").asString(null),
                    value.required("forwardDlrUrl").asString(null), value.required("dlrMask").asInt(),
                    HttpCallbackFormat.valueOf(value.required("httpCallbackFormat").asString()));
        } catch (RuntimeException failure) {
            throw new IllegalStateException("providerCorrelation|error|action:decode|reason:invalidReturnMetadata");
        }
    }

    private static IllegalStateException storageFailure(String operation, SQLException failure) {
        // Driver diagnostics may include callback data.
        return new IllegalStateException("providerCorrelation|error|action:" + operation + "|sqlState:" + failure.getSQLState());
    }
}
