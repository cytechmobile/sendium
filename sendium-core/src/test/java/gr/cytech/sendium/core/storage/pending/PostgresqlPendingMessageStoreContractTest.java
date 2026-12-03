package gr.cytech.sendium.core.storage.pending;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.storage.PendingMessageStore;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlPendingMessageStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.SQLException;
import java.time.Clock;

class PostgresqlPendingMessageStoreContractTest extends PendingMessageStoreContract {
    private static final PostgreSQLContainer POSTGRESQL = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("pending_contract").withUsername("sendium").withPassword("sendium-test");
    private static PGSimpleDataSource dataSource;

    @BeforeAll
    static void startDatabase() {
        POSTGRESQL.start();
        dataSource = new PGSimpleDataSource();
        dataSource.setURL(POSTGRESQL.getJdbcUrl());
        dataSource.setUser(POSTGRESQL.getUsername());
        dataSource.setPassword(POSTGRESQL.getPassword());
        Flyway.configure().dataSource(dataSource).schemas("sendium").defaultSchema("sendium")
                .locations("classpath:db/sendium/postgresql").load().migrate();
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

    @AfterAll
    static void stopDatabase() {
        POSTGRESQL.stop();
    }

    @Override
    PendingMessageStore<StandardMessage> createStore(int capacity) {
        return createStore(capacity, Clock.systemUTC());
    }

    @Override
    PendingMessageStore<StandardMessage> createStore(int capacity, Clock clock) {
        return new PostgresqlPendingMessageStore(dataSource, capacity, clock);
    }

    @Override
    String expectedBackend() {
        return "postgresql";
    }

    @Override
    boolean expectedDurability() {
        return true;
    }
}
