package gr.cytech.sendium.core.queue;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.regex.Pattern;

/** Persistent, destructive queue for standalone Sendium work. */
public final class PostgresqlQueue extends JdbcQueue {
    private static final String SCHEMA = "sendium_outbound.";
    private static final String ACCEPTED = "accepted_queue";
    private static final Pattern WORKER_TABLE_PREFIX = Pattern.compile("[a-z_][a-z0-9_]{0,56}");

    private PostgresqlQueue(DataSource dataSource, String table, boolean priorities) {
        super(dataSource, SCHEMA + table, priorities, dataSource, "?::jsonb");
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

    @Override
    String rowLockClause() {
        return "FOR UPDATE SKIP LOCKED";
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
