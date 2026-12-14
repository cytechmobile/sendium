package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.storage.file.OutboundDatabaseFile;

import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Standalone provider correlations persisted in a local SQLite file. */
public final class FileProviderCorrelationMap extends JdbcProviderCorrelationMap {
    private static final int APPLICATION_ID = 0x534F5543; // SOUC
    private static final String SCHEMA = """
            CREATE TABLE provider_correlation (
                provider_name TEXT NOT NULL,
                provider_message_id TEXT NOT NULL,
                source_id TEXT NOT NULL,
                accepted_at INTEGER NOT NULL,
                return_metadata TEXT NOT NULL,
                PRIMARY KEY (provider_name, provider_message_id)
            ) STRICT
            """;
    private static final String EXPIRY_INDEX = """
            CREATE INDEX provider_correlation_accepted_at_idx ON provider_correlation (accepted_at)
            """;

    public FileProviderCorrelationMap(Path directory) {
        this(directory, Clock.systemUTC());
    }

    FileProviderCorrelationMap(Path directory, Clock clock) {
        super(OutboundDatabaseFile.open(directory.resolve("provider-correlation.db"), APPLICATION_ID, SCHEMA, EXPIRY_INDEX),
                clock, "provider_correlation", "?", "?");
    }

    @Override
    Long timestamp(Instant instant) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, instant.truncatedTo(ChronoUnit.MICROS));
    }

    @Override
    Instant readTimestamp(ResultSet rows, int column) throws SQLException {
        return Instant.EPOCH.plus(rows.getLong(column), ChronoUnit.MICROS);
    }
}
