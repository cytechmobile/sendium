package gr.cytech.sendium.app.storage;

import io.quarkus.test.QuarkusExtensionTest;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.SQLException;

final class PostgresqlPendingTestSupport implements AutoCloseable {
    final PostgreSQLContainer container = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("sendium").withUsername("sendium").withPassword("sendium-test");
    final PGSimpleDataSource source = new PGSimpleDataSource();

    private void start() {
        container.start();
        source.setURL(container.getJdbcUrl());
        source.setUser(container.getUsername());
        source.setPassword(container.getPassword());
        source.setConnectTimeout(2);
        source.setSocketTimeout(5);
    }

    void migrate() {
        start();
        Flyway.configure().dataSource(source).schemas("sendium").defaultSchema("sendium")
                .locations("classpath:db/sendium/postgresql").load().migrate();
    }

    QuarkusExtensionTest configure(QuarkusExtensionTest application) {
        return application
                .setBeforeAllCustomizer(() -> {
                    start();
                    application.overrideConfigKey("quarkus.datasource.sendium.jdbc.url", container.getJdbcUrl())
                            .overrideConfigKey("quarkus.datasource.sendium.username", container.getUsername())
                            .overrideConfigKey("quarkus.datasource.sendium.password", container.getPassword());
                })
                .overrideConfigKey("quarkus.datasource.sendium.db-kind", "postgresql")
                .overrideConfigKey("quarkus.datasource.sendium.active", "true")
                .overrideConfigKey("quarkus.datasource.sendium.devservices.enabled", "false")
                .overrideConfigKey("quarkus.flyway.sendium.active", "true")
                .overrideConfigKey("quarkus.flyway.sendium.migrate-at-start", "true")
                .overrideConfigKey("quarkus.flyway.sendium.locations", "db/sendium/postgresql")
                .overrideConfigKey("quarkus.flyway.sendium.schemas", "sendium")
                .overrideConfigKey("quarkus.flyway.sendium.default-schema", "sendium")
                .overrideConfigKey(MessageStorageProfile.PENDING_BACKEND, "postgresql")
                .setAfterAllCustomizer(this::close);
    }

    int retained() throws SQLException {
        try (var connection = source.getConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT count(*) FROM sendium.message_source")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    @Override
    public void close() {
        container.stop();
    }
}
