package gr.cytech.sendium.core.storage.file;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

/** Initializes a fresh SQLite file for one standalone queue or the correlation map. */
public final class OutboundDatabaseFile {
    private OutboundDatabaseFile() {
    }

    public static DataSource open(Path database, int applicationId, String... schema) {
        var path = database.toAbsolutePath().normalize();
        try {
            Files.createDirectories(path.getParent());
        } catch (IOException failure) {
            throw new IllegalStateException("outboundFile|error|reason:directoryUnavailable");
        }
        var config = new SQLiteConfig();
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL);
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        config.setBusyTimeout(5_000);
        var source = new SQLiteDataSource(config);
        source.setUrl("jdbc:sqlite:" + path.toUri().toASCIIString());
        try (var connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                int existingId;
                try (var rows = statement.executeQuery("PRAGMA application_id")) {
                    rows.next();
                    existingId = rows.getInt(1);
                }
                if (existingId == 0) {
                    try (var rows = statement.executeQuery("SELECT 1 FROM sqlite_schema LIMIT 1")) {
                        if (rows.next()) {
                            throw new IllegalStateException("outboundFile|error|reason:unexpectedDatabase");
                        }
                    }
                    for (String ddl : schema) {
                        statement.executeUpdate(ddl);
                    }
                    statement.execute("PRAGMA application_id = " + applicationId);
                    statement.execute("PRAGMA user_version = 1");
                } else {
                    try (var rows = statement.executeQuery("PRAGMA user_version")) {
                        if (existingId != applicationId || !rows.next() || rows.getInt(1) != 1) {
                            throw new IllegalStateException("outboundFile|error|reason:unsupportedDatabase");
                        }
                    }
                }
                connection.commit();
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("outboundFile|error|reason:databaseUnavailable|sqlState:" + failure.getSQLState());
        }
        return source;
    }
}
