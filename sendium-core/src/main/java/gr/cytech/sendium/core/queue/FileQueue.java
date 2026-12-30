package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.storage.OutboundDatabaseFile;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteErrorCode;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.regex.Pattern;

/** A destructive queue persisted in one local SQLite file. */
public final class FileQueue extends PersistentQueue {
    private static final int APPLICATION_ID = 0x534F5551;
    private static final Pattern WORKER_NAME = Pattern.compile("[a-z_][a-z0-9_]{0,56}");
    private static final String SCHEMA = """
            CREATE TABLE queue_work (
                id INTEGER PRIMARY KEY,
                priority INTEGER NOT NULL,
                payload TEXT NOT NULL
            ) STRICT
            """;

    private FileQueue(Path database, boolean priorities) {
        super(new FileStorage(database, priorities));
    }

    public static FileQueue accepted(Path directory) {
        return new FileQueue(directory.resolve("accepted.db"), false);
    }

    public static FileQueue worker(Path directory, String instance, boolean priorities) {
        if (!WORKER_NAME.matcher(instance).matches()) {
            throw new IllegalArgumentException("queueConfiguration|error|reason:invalidWorkerFileName");
        }
        return new FileQueue(directory.resolve("worker_" + instance + ".db"), priorities);
    }

    private static final class FileStorage extends JdbcQueue {
        private FileStorage(Path database, boolean priorities) {
            super(OutboundDatabaseFile.open(database, APPLICATION_ID, SCHEMA), "queue_work", priorities,
                    database.toAbsolutePath().normalize(), "?");
        }

        @Override
        String dequeueSql(String order) {
            // WHY: SQLite's IMMEDIATE transaction serializes writers before selecting rows.
            return """
                    DELETE FROM %s WHERE id IN (
                        SELECT id FROM %s ORDER BY %s LIMIT ?
                    ) RETURNING id, priority, payload
                    """.formatted(table, table, order);
        }

        @Override
        void configureEnqueueTimeout(PreparedStatement statement, int millis) throws SQLException {
            statement.getConnection().unwrap(SQLiteConnection.class).setBusyTimeout(millis);
        }

        @Override
        boolean enqueueTimedOut(SQLException failure) {
            return (failure.getErrorCode() & 0xff) == SQLiteErrorCode.SQLITE_BUSY.code || super.enqueueTimedOut(failure);
        }
    }
}
