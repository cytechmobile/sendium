package gr.cytech.sendium.core.storage.postgresql;

import org.postgresql.ds.PGSimpleDataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Test-only logical JDBC calls, not a count of driver/network round trips or PostgreSQL statements. */
final class JdbcOperationCounter extends PGSimpleDataSource {
    private final AtomicLong queries = new AtomicLong();
    private final AtomicLong updates = new AtomicLong();
    private final AtomicLong executions = new AtomicLong();
    private final AtomicLong batches = new AtomicLong();
    private final AtomicLong batchEntries = new AtomicLong();
    private final AtomicLong commits = new AtomicLong();
    private final AtomicLong rollbacks = new AtomicLong();
    private final AtomicLong connections = new AtomicLong();
    private final AtomicLong jdbcNanos = new AtomicLong();

    @Override
    public Connection getConnection() throws SQLException {
        Connection real = super.getConnection();
        connections.incrementAndGet();
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    boolean transaction = method.getName().equals("commit") || method.getName().equals("rollback");
                    if (method.getName().equals("commit")) {
                        commits.incrementAndGet();
                    } else if (method.getName().equals("rollback")) {
                        rollbacks.incrementAndGet();
                    }
                    long started = transaction ? System.nanoTime() : 0;
                    try {
                        Object result = method.invoke(real, args);
                        return result instanceof Statement statement ? observe(statement) : result;
                    } catch (InvocationTargetException exception) {
                        throw exception.getCause();
                    } finally {
                        if (transaction) {
                            jdbcNanos.addAndGet(System.nanoTime() - started);
                        }
                    }
                });
    }

    private Statement observe(Statement real) {
        var pendingEntries = new AtomicInteger();
        Class<?> type = real instanceof CallableStatement ? CallableStatement.class :
                real instanceof PreparedStatement ? PreparedStatement.class : Statement.class;
        return (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> {
                    String name = method.getName();
                    boolean execution = switch (name) {
                        case "executeQuery" -> {
                            queries.incrementAndGet();
                            yield true;
                        }
                        case "executeUpdate", "executeLargeUpdate" -> {
                            updates.incrementAndGet();
                            yield true;
                        }
                        case "execute" -> {
                            executions.incrementAndGet();
                            yield true;
                        }
                        case "executeBatch", "executeLargeBatch" -> {
                            batches.incrementAndGet();
                            batchEntries.addAndGet(pendingEntries.getAndSet(0));
                            yield true;
                        }
                        default -> false;
                    };
                    long started = execution ? System.nanoTime() : 0;
                    try {
                        Object result = method.invoke(real, args);
                        if (name.equals("addBatch")) {
                            pendingEntries.incrementAndGet();
                        } else if (name.equals("clearBatch")) {
                            pendingEntries.set(0);
                        }
                        return result;
                    } catch (InvocationTargetException exception) {
                        throw exception.getCause();
                    } finally {
                        if (execution) {
                            jdbcNanos.addAndGet(System.nanoTime() - started);
                        }
                    }
                });
    }

    Counts snapshot() {
        return new Counts(queries.get(), updates.get(), executions.get(), batches.get(), batchEntries.get(),
                commits.get(), rollbacks.get(), connections.get(), jdbcNanos.get());
    }

    record Counts(long queries, long updates, long executions, long batches, long batchEntries,
                  long commits, long rollbacks, long connections, long jdbcNanos) {
        long sqlCalls() {
            return queries + updates + executions + batches;
        }

        Counts since(Counts previous) {
            return new Counts(queries - previous.queries, updates - previous.updates,
                    executions - previous.executions, batches - previous.batches, batchEntries - previous.batchEntries,
                    commits - previous.commits, rollbacks - previous.rollbacks,
                    connections - previous.connections, jdbcNanos - previous.jdbcNanos);
        }
    }
}
