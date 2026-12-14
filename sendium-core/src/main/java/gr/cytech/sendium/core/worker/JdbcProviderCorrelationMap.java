package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.DlrReturnMetadata.DeliveryChannel;
import gr.cytech.sendium.core.message.DlrReturnMetadata.HttpCallbackFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/** Shared SQL operations and metadata format for the durable provider correlation maps. */
abstract class JdbcProviderCorrelationMap implements ProviderCorrelationMap {
    private static final Logger logger = LoggerFactory.getLogger(JdbcProviderCorrelationMap.class);
    private static final Duration CLEANUP_INTERVAL = Duration.ofHours(1);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final String putSql;
    private final String findSql;
    private final String removeSql;
    private final String expireSql;
    private final DataSource dataSource;
    private final Clock clock;
    private final AtomicReference<Instant> nextCleanup = new AtomicReference<>(Instant.MIN);

    JdbcProviderCorrelationMap(DataSource dataSource, Clock clock, String table, String sourceIdParameter,
                               String metadataParameter) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.clock = Objects.requireNonNull(clock);
        putSql = """
            INSERT INTO %s
                (provider_name, provider_message_id, source_id, accepted_at, return_metadata)
            VALUES (?, ?, %s, ?, %s)
            ON CONFLICT (provider_name, provider_message_id) DO UPDATE SET
                source_id = EXCLUDED.source_id, accepted_at = EXCLUDED.accepted_at,
                return_metadata = EXCLUDED.return_metadata
            """.formatted(table, sourceIdParameter, metadataParameter);
        findSql = """
            SELECT source_id, return_metadata, accepted_at FROM %s
            WHERE provider_name = ? AND provider_message_id = ? AND accepted_at > ?
            """.formatted(table);
        removeSql = """
            DELETE FROM %s
            WHERE provider_name = ? AND provider_message_id = ?
                AND source_id = %s AND accepted_at = ? AND return_metadata = %s
            """.formatted(table, sourceIdParameter, metadataParameter);
        expireSql = "DELETE FROM " + table + " WHERE accepted_at <= ?";
    }

    abstract Object timestamp(Instant instant);

    abstract Instant readTimestamp(ResultSet rows, int column) throws SQLException;

    @Override
    public void put(Key key, Correlation correlation) {
        Instant now = clock.instant();
        evictExpired(now);
        if (!correlation.acceptedAt().truncatedTo(ChronoUnit.MICROS).isAfter(now.minus(RETENTION))) {
            return;
        }
        write(putSql, key, correlation, "put");
    }

    @Override
    public Optional<Correlation> find(Key key) {
        Instant now = clock.instant();
        evictExpired(now);
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(findSql)) {
            bindKey(statement, key);
            statement.setObject(3, timestamp(now.minus(RETENTION)));
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Correlation(rows.getString(1), decode(rows.getString(2)), readTimestamp(rows, 3)));
            }
        } catch (SQLException failure) {
            throw storageFailure("find", failure);
        }
    }

    @Override
    public void remove(Key key, Correlation correlation) {
        write(removeSql, key, correlation, "remove");
    }

    private void write(String sql, Key key, Correlation correlation, String operation) {
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(sql)) {
            bindKey(statement, key);
            statement.setString(3, correlation.sourceId());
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
             var statement = connection.prepareStatement(expireSql)) {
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
