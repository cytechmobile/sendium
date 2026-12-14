package gr.cytech.sendium.core.worker;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/** PostgreSQL implementation of the standalone provider correlation map. */
public final class PostgresqlProviderCorrelationMap extends JdbcProviderCorrelationMap {
    public PostgresqlProviderCorrelationMap(DataSource dataSource) {
        this(dataSource, Clock.systemUTC());
    }

    PostgresqlProviderCorrelationMap(DataSource dataSource, Clock clock) {
        super(dataSource, clock, "sendium_outbound.provider_correlation", "?::uuid", "?::jsonb");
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
