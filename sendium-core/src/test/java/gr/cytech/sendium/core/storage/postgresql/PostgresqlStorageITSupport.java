package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

abstract class PostgresqlStorageITSupport {
    private static final PostgreSQLContainer POSTGRESQL = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("sendium").withUsername("sendium").withPassword("sendium-test");
    static PGSimpleDataSource dataSource;

    @BeforeAll
    static void startDatabase() {
        POSTGRESQL.start();
        dataSource = configure(new PGSimpleDataSource());
        Flyway.configure().dataSource(dataSource).schemas("sendium").defaultSchema("sendium")
                .locations("classpath:db/sendium/postgresql").load().migrate();
    }

    @AfterAll
    static void stopDatabase() {
        POSTGRESQL.stop();
    }

    @BeforeEach
    void clearSources() throws SQLException {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                    TRUNCATE sendium.message_execution_source, sendium.message_execution, sendium.message_source,
                        sendium.multipart_member, sendium.multipart_group
                    """);
        }
    }

    static <T extends PGSimpleDataSource> T configure(T source) {
        source.setURL(POSTGRESQL.getJdbcUrl());
        source.setUser(POSTGRESQL.getUsername());
        source.setPassword(POSTGRESQL.getPassword());
        source.setConnectTimeout(2);
        source.setSocketTimeout(5);
        return source;
    }

    static SourceId source() {
        return new SourceId(UUID.randomUUID());
    }

    static StandardMessage message(SourceId source, String body) {
        var message = new StandardMessage();
        message.serial = source.value().toString();
        message.body = body;
        message.priority = 2;
        message.from = "sender";
        message.to = "recipient";
        return message;
    }

    static int count(String table) throws SQLException {
        try (var connection = dataSource.getConnection();
             var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT count(*) FROM sendium." + table)) {
            assertThat(row.next()).isTrue();
            return row.getInt(1);
        }
    }

    static void assertReason(Runnable action, OutboundStorageException.Reason reason) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(OutboundStorageException.class,
                failure -> assertThat(failure.reason()).isEqualTo(reason));
    }

    static final class FaultDataSource extends PGSimpleDataSource {
        enum Failure { NONE, BEFORE_COMMIT, AFTER_COMMIT }
        final AtomicReference<Failure> next = new AtomicReference<>(Failure.NONE);
        final AtomicReference<Failure> nextSelected = new AtomicReference<>(Failure.NONE);
        final AtomicInteger selectedWritesBeforeFailure = new AtomicInteger(1);
        final AtomicReference<Connection> session = new AtomicReference<>();
        final AtomicInteger borrows = new AtomicInteger();
        final AtomicBoolean failRollback = new AtomicBoolean();

        @Override
        public Connection getConnection() throws SQLException {
            Connection real = super.getConnection();
            session.set(real);
            borrows.incrementAndGet();
            var selectedWrites = new AtomicInteger();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("prepareStatement") && args[0].toString().contains("SET status = 'SELECTED'")) {
                            selectedWrites.incrementAndGet();
                        }
                        if (method.getName().equals("rollback") && failRollback.get()) {
                            throw new SQLTransientConnectionException("injected rollback failure");
                        }
                        Failure failure = Failure.NONE;
                        if (method.getName().equals("commit")) {
                            if (selectedWrites.get() >= selectedWritesBeforeFailure.get()) {
                                failure = nextSelected.getAndSet(Failure.NONE);
                            }
                            if (failure != Failure.NONE || nextSelected.get() == Failure.NONE) {
                                selectedWrites.set(0);
                            }
                            if (failure == Failure.NONE) {
                                failure = next.getAndSet(Failure.NONE);
                            }
                        }
                        if (method.getName().equals("rollback")) {
                            selectedWrites.set(0);
                        }
                        if (failure == Failure.BEFORE_COMMIT) {
                            throw new SQLTransientConnectionException("injected before commit");
                        }
                        try {
                            Object result = method.invoke(real, args);
                            if (failure == Failure.AFTER_COMMIT) {
                                throw new SQLTransientConnectionException("injected lost commit response");
                            }
                            return result;
                        } catch (InvocationTargetException exception) {
                            throw exception.getCause();
                        }
                    });
        }
    }
}
