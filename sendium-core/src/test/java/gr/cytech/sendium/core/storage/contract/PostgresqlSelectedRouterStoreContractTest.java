package gr.cytech.sendium.core.storage.contract;

import gr.cytech.sendium.core.storage.postgresql.PostgresqlPendingMessageStore;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlSelectedRouterStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.SQLException;

class PostgresqlSelectedRouterStoreContractTest extends SelectedRouterStoreContract {
    private static final PostgreSQLContainer POSTGRESQL = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("selected_contract").withUsername("sendium").withPassword("sendium-test");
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
    Stores createStores(int pendingCapacity, int selectedCapacity) {
        var pending = new PostgresqlPendingMessageStore(dataSource, pendingCapacity);
        return new Stores(pending, new PostgresqlSelectedRouterStore(pending, selectedCapacity));
    }
}
