package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.storage.OutboundStage;
import gr.cytech.sendium.core.storage.OutboundStorageException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import static gr.cytech.sendium.core.storage.OutboundStage.Role.PENDING;
import static gr.cytech.sendium.core.storage.OutboundStage.State;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.INVALID_TRANSITION;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.OWNERSHIP_CONFLICT;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;

/**
 * One borrowed session owns both the advisory lock and all outbound transactions. It never reconnects
 * transparently: losing this session cannot leave a stale processor writing through another connection.
 * A lock protects storage, not provider requests already in flight.
 */
final class PostgresqlOutboundDatabase implements AutoCloseable {
    private static final int LOCK_NAMESPACE = 0x53454E44;
    private static final int LOCK_OUTBOUND = 0x4F555442;
    final ReentrantLock lock = new ReentrantLock();
    final Condition changed = lock.newCondition();
    private final DataSource source;
    private Connection connection;
    private boolean owned;
    private State state = State.NEW;

    PostgresqlOutboundDatabase(DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    boolean open() {
        lock.lock();
        try {
            if (state == State.READY) {
                requireReady(PENDING);
                return false;
            }
            if (state != State.NEW) {
                throw new OutboundStorageException(PENDING, INVALID_TRANSITION,
                        "pendingLifecycle|error|reason:cannotReopen");
            }
            try {
                connection = source.getConnection();
                connection.setAutoCommit(true);
                try (var statement = connection.prepareStatement("SELECT pg_try_advisory_lock(?, ?)")) {
                    statement.setInt(1, LOCK_NAMESPACE);
                    statement.setInt(2, LOCK_OUTBOUND);
                    try (var row = statement.executeQuery()) {
                        owned = row.next() && row.getBoolean(1);
                    }
                }
                if (!owned) {
                    throw new OutboundStorageException(PENDING, OWNERSHIP_CONFLICT,
                            "pendingOwnership|error|reason:databaseAlreadyOwned");
                }
                state = State.READY;
                return true;
            } catch (SQLException failure) {
                throw fail(PENDING, "pendingOpen", failure);
            } catch (RuntimeException failure) {
                failClosed(failure);
                throw failure;
            }
        } finally {
            lock.unlock();
        }
    }

    <T> T transaction(OutboundStage.Role role, String operation, SqlAction<T> action) {
        lock.lock();
        try {
            requireReady(role);
            try {
                connection.setAutoCommit(false);
                T result = action.apply(connection);
                connection.commit();
                connection.setAutoCommit(true);
                return result;
            } catch (SQLException failure) {
                rollback(failure);
                throw fail(role, operation, failure);
            } catch (RuntimeException | Error failure) {
                rollback(failure);
                if (state == State.READY && failure instanceof OutboundStorageException storage &&
                        storage.reason() != UNAVAILABLE) {
                    try {
                        connection.setAutoCommit(true);
                    } catch (SQLException reset) {
                        failure.addSuppressed(reset);
                        failClosed(failure);
                    }
                } else {
                    failClosed(failure);
                }
                throw failure;
            }
        } finally {
            lock.unlock();
        }
    }

    void requireReady(OutboundStage.Role role) {
        if (state != State.READY) {
            throw new OutboundStorageException(role, UNAVAILABLE,
                    "outboundStorage|error|backend:postgresql|reason:notReady");
        }
    }

    OutboundStage.Status status() {
        lock.lock();
        try {
            return new OutboundStage.Status("postgresql", true, state);
        } finally {
            lock.unlock();
        }
    }

    OutboundStorageException fail(OutboundStage.Role role, String operation, Throwable cause) {
        var failure = new OutboundStorageException(role, UNAVAILABLE,
                operation + "|error|backend:postgresql|reason:databaseFailure", cause);
        failClosed(failure);
        return failure;
    }

    void failClosed(Throwable failure) {
        lock.lock();
        try {
            state = State.FAILED;
            changed.signalAll();
            release(failure);
        } finally {
            lock.unlock();
        }
    }

    private void rollback(Throwable failure) {
        try {
            connection.rollback();
        } catch (SQLException rollback) {
            failure.addSuppressed(rollback);
            failClosed(failure);
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            state = State.CLOSED;
            changed.signalAll();
            release(null);
        } finally {
            lock.unlock();
        }
    }

    private void release(Throwable prior) {
        if (connection == null) {
            return;
        }
        SQLException failure = null;
        try {
            if (owned) {
                // setAutoCommit(true) commits an active transaction. Roll back first; if rollback
                // cannot be established, abort below rather than accidentally publishing failed work.
                if (!connection.getAutoCommit()) {
                    connection.rollback();
                }
                connection.setAutoCommit(true);
                try (var statement = connection.prepareStatement("SELECT pg_advisory_unlock(?, ?)")) {
                    statement.setInt(1, LOCK_NAMESPACE);
                    statement.setInt(2, LOCK_OUTBOUND);
                    statement.execute();
                }
            }
        } catch (SQLException unlock) {
            failure = unlock;
            try {
                // Do not return a possibly still-locked physical session to a shared pool.
                connection.abort(Runnable::run);
            } catch (SQLException abort) {
                failure.addSuppressed(abort);
            }
        } finally {
            try {
                connection.close();
            } catch (SQLException close) {
                if (failure == null) {
                    failure = close;
                } else {
                    failure.addSuppressed(close);
                }
            }
            connection = null;
            owned = false;
        }
        if (failure != null) {
            if (prior != null) {
                prior.addSuppressed(failure);
            } else {
                throw new OutboundStorageException(PENDING, UNAVAILABLE,
                        "pendingClose|error|reason:sessionReleaseFailed", failure);
            }
        }
    }

    @FunctionalInterface
    interface SqlAction<T> {
        T apply(Connection connection) throws SQLException;
    }
}
