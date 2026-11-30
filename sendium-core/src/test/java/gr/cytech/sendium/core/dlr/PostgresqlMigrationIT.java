package gr.cytech.sendium.core.dlr;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlMigrationIT {
    private static final String MIGRATION_LOCATION = "classpath:db/sendium/postgresql";
    private static final PostgreSQLContainer POSTGRESQL = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("sendium")
            .withUsername("sendium")
            .withPassword("sendium-test");

    private static Flyway flyway;
    private static MigrateResult initialMigration;

    @BeforeAll
    static void migrateSchema() {
        POSTGRESQL.start();
        flyway = Flyway.configure()
                .dataSource(POSTGRESQL.getJdbcUrl(), POSTGRESQL.getUsername(), POSTGRESQL.getPassword())
                .locations(MIGRATION_LOCATION)
                .schemas("sendium")
                .defaultSchema("sendium")
                .load();
        initialMigration = flyway.migrate();
    }

    @AfterAll
    static void stopPostgresql() {
        POSTGRESQL.stop();
    }

    @Test
    void freshSharedSchema() throws SQLException {
        assertThat(initialMigration.success).isTrue();
        assertThat(initialMigration.migrationsExecuted).isEqualTo(5);

        try (Connection connection = connection()) {
            assertThat(loadNames(connection,
                    "SELECT table_name FROM information_schema.tables WHERE table_schema = 'sendium'"))
                    .containsExactlyInAnyOrder("dlr_message", "provider_correlation", "flyway_schema_history",
                            "message_source", "message_execution", "message_execution_source", "multipart_group", "multipart_member");
            assertThat(loadNames(connection,
                    "SELECT indexname FROM pg_indexes WHERE schemaname = 'sendium'"))
                    .contains("dlr_message_created_at_idx",
                            "dlr_message_http_due_idx",
                            "dlr_message_smpp_replay_idx",
                            "provider_correlation_created_at_idx",
                            "provider_correlation_gateway_message_idx",
                            "message_source_recovery_idx", "message_execution_ready_idx",
                            "multipart_group_matching_idx", "multipart_group_due_idx", "multipart_member_original_idx",
                            "multipart_member_group_idx", "multipart_member_duplicates_idx", "message_execution_selected_idx",
                            "message_execution_routed_idx", "message_execution_terminal_idx", "message_execution_cleanup_sources_idx");
            assertThat(loadIndexDefinition(connection, "dlr_message_http_due_idx"))
                    .contains("next_attempt_at")
                    .contains("delivery_channel = 'HTTP'")
                    .contains("delivery_status = 'PENDING'");
            assertThat(loadIndexDefinition(connection, "dlr_message_smpp_replay_idx"))
                    .contains("system_id", "resolved_at")
                    .contains("delivery_channel = 'SMPP'")
                    .contains("delivery_status = 'PENDING'");
            assertThat(loadColumnType(connection, "dlr_message", "gateway_message_id")).isEqualTo("uuid");
            assertThat(loadColumnNames(connection, "dlr_message"))
                    .contains("dlr_state", "error_code", "delivery_channel", "delivery_status",
                            "delivery_attempt_count", "last_attempt_at", "next_attempt_at",
                            "claimed_until", "last_delivery_result", "resolved_at", "dlr_mask", "http_callback_format")
                    .doesNotContain("generation_id");
        }
    }

    @Test
    void receiptMaskDefaultsToBothTerminalEventsAndRejectsUnsupportedBits() throws SQLException {
        UUID gatewayId = UUID.randomUUID();
        try (Connection connection = connection()) {
            insertMessage(connection, gatewayId);
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT dlr_mask FROM sendium.dlr_message WHERE gateway_message_id = ?")) {
                statement.setObject(1, gatewayId);
                try (ResultSet rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(3);
                }
            }
            for (int mask : new int[]{-1, 4, 8, 16}) {
                assertThatThrownBy(() -> {
                    try (PreparedStatement statement = connection.prepareStatement(
                            "UPDATE sendium.dlr_message SET dlr_mask = ? WHERE gateway_message_id = ?")) {
                        statement.setInt(1, mask);
                        statement.setObject(2, gatewayId);
                        statement.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM sendium.dlr_message WHERE gateway_message_id = ?")) {
                statement.setObject(1, gatewayId);
                statement.executeUpdate();
            }
        }
    }

    @Test
    void migrationIsIdempotent() {
        MigrateResult repeatedMigration = flyway.migrate();

        assertThat(repeatedMigration.success).isTrue();
        assertThat(repeatedMigration.migrationsExecuted).isZero();
    }

    @Test
    void rejectsRetainedLegacySchema() throws SQLException {
        try (var legacy = new PostgreSQLContainer("postgres:17-alpine")
                .withDatabaseName("legacy_probe").withUsername("sendium").withPassword("sendium-test")) {
            legacy.start();
            try (Connection connection = legacy.createConnection("");
                 Statement statement = connection.createStatement()) {
                statement.execute("CREATE SCHEMA sendium_dlr");
                statement.execute("CREATE TABLE sendium_dlr.dlr_message (gateway_message_id UUID PRIMARY KEY)");
                statement.execute("INSERT INTO sendium_dlr.dlr_message VALUES ('00000000-0000-0000-0000-000000000001')");
                var migration = Flyway.configure()
                        .dataSource(legacy.getJdbcUrl(), legacy.getUsername(), legacy.getPassword())
                        .locations(MIGRATION_LOCATION).schemas("sendium").defaultSchema("sendium").load();

                assertThatThrownBy(migration::migrate)
                        .isInstanceOf(org.flywaydb.core.api.FlywayException.class)
                        .hasStackTraceContaining("sendiumSchema|error|reason:legacySchemaPresent");
                assertThat(loadCount(connection, "sendium_dlr.dlr_message")).isOne();
                assertThat(loadNames(connection,
                        "SELECT table_name FROM information_schema.tables WHERE table_schema = 'sendium'"))
                        .doesNotContain("dlr_message", "provider_correlation");
            }
        }
    }

    @Test
    void callbackFormatDefaultsToGetAndRejectsUnsupportedFormats() throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection connection = connection()) {
            insertMessage(connection, id);
            try {
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT http_callback_format FROM sendium.dlr_message WHERE gateway_message_id = ?")) {
                    statement.setObject(1, id);
                    try (ResultSet row = statement.executeQuery()) {
                        assertThat(row.next()).isTrue();
                        assertThat(row.getString(1)).isEqualTo("KANNEL_GET");
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE sendium.dlr_message SET http_callback_format = ? WHERE gateway_message_id = ?")) {
                    statement.setObject(2, id);
                    statement.setString(1, "JSON_POST");
                    assertThat(statement.executeUpdate()).isOne();
                    statement.setString(1, "UNKNOWN");
                    assertThatThrownBy(statement::executeUpdate).isInstanceOf(SQLException.class);
                    statement.setString(1, null);
                    assertThatThrownBy(statement::executeUpdate).isInstanceOf(SQLException.class);
                }
            } finally {
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM sendium.dlr_message WHERE gateway_message_id = ?")) {
                    statement.setObject(1, id);
                    statement.executeUpdate();
                }
            }
        }
    }

    @Test
    void schemaRejectsInvalidProviderAndDeliveryStates() throws SQLException {
        try (Connection connection = connection()) {
            assertInvalidMessage(connection, "UNKNOWN", "NONE", "WAITING_PROVIDER", 0, null, null);
            assertInvalidMessage(connection, "ACCEPTED", "HTTP", "WAITING_PROVIDER", 0,
                    "system", "https://example.test/dlr");
            assertInvalidMessage(connection, "SENT", "MAIL", "WAITING_PROVIDER", 0, null, null);
            assertInvalidMessage(connection, "SENT", "HTTP", "DONE", 0,
                    "system", "https://example.test/dlr");
            assertInvalidMessage(connection, "SENT", "HTTP", "WAITING_PROVIDER", -1,
                    "system", "https://example.test/dlr");
        }
    }

    @Test
    void schemaRequiresValidChannelTargets() throws SQLException {
        try (Connection connection = connection()) {
            for (String blank : List.of("", "   ", "\t\n")) {
                assertInvalidMessage(connection, "SENT", "HTTP", "WAITING_PROVIDER", 0, "system", blank);
                assertInvalidMessage(connection, "SENT", "SMPP", "WAITING_PROVIDER", 0, blank,
                        "https://example.test/dlr");
            }
            assertInvalidMessage(connection, "SENT", "HTTP", "WAITING_PROVIDER", 0, "system", null);
            assertInvalidMessage(connection, "SENT", "SMPP", "WAITING_PROVIDER", 0, null,
                    "https://example.test/dlr");
        }
    }

    @Test
    void providerCorrelationReferencesDlrMessageAndCascades() throws SQLException {
        UUID gatewayId = UUID.randomUUID();
        try (Connection connection = connection()) {
            insertMessage(connection, gatewayId);
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO sendium.provider_correlation
                        (provider_name, provider_message_id, gateway_message_id)
                    VALUES ('provider', 'message', ?)
                    """)) {
                statement.setObject(1, gatewayId);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM sendium.dlr_message WHERE gateway_message_id = ?")) {
                statement.setObject(1, gatewayId);
                statement.executeUpdate();
            }
            assertThat(loadCount(connection, "sendium.provider_correlation")).isZero();
        }
    }

    @Test
    void schemaRequiresExplicitProviderOutcome() throws SQLException {
        try (Connection connection = connection()) {
            assertThatThrownBy(() -> {
                try (PreparedStatement statement = connection.prepareStatement("""
                        INSERT INTO sendium.dlr_message (gateway_message_id, provider_status)
                        VALUES (?, 'SENT')
                        """)) {
                    statement.setObject(1, UUID.randomUUID());
                    statement.executeUpdate();
                }
            }).isInstanceOf(SQLException.class);
        }
    }

    private static void assertInvalidMessage(Connection connection, String providerStatus, String channel,
                                             String deliveryStatus, int attempts, String systemId,
                                             String callbackUrl) {
        assertThatThrownBy(() -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO sendium.dlr_message
                        (gateway_message_id, provider_name, provider_message_id, provider_status,
                         delivery_channel, delivery_status, delivery_attempt_count, system_id, forward_dlr_url)
                    VALUES (?, 'provider', 'message', ?, ?, ?, ?, ?, ?)
                    """)) {
                statement.setObject(1, UUID.randomUUID());
                statement.setString(2, providerStatus);
                statement.setString(3, channel);
                statement.setString(4, deliveryStatus);
                statement.setInt(5, attempts);
                statement.setString(6, systemId);
                statement.setString(7, callbackUrl);
                statement.executeUpdate();
            }
        }).isInstanceOf(SQLException.class);
    }

    private static void insertMessage(Connection connection, UUID gatewayId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO sendium.dlr_message
                    (gateway_message_id, provider_name, provider_message_id, provider_status,
                     delivery_channel, delivery_status, forward_dlr_url)
                VALUES (?, 'provider', 'message', 'SENT', 'HTTP', 'WAITING_PROVIDER',
                        'https://example.test/dlr')
                """)) {
            statement.setObject(1, gatewayId);
            statement.executeUpdate();
        }
    }

    private static Connection connection() throws SQLException {
        return POSTGRESQL.createConnection("");
    }

    private static Set<String> loadNames(Connection connection, String sql) throws SQLException {
        Set<String> names = new HashSet<>();
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                names.add(resultSet.getString(1));
            }
        }
        return names;
    }

    private static Set<String> loadColumnNames(Connection connection, String tableName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = 'sendium' AND table_name = ?
                """)) {
            statement.setString(1, tableName);
            Set<String> names = new HashSet<>();
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    names.add(resultSet.getString(1));
                }
            }
            return names;
        }
    }

    private static String loadColumnType(Connection connection, String tableName,
                                         String columnName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT data_type FROM information_schema.columns
                WHERE table_schema = 'sendium' AND table_name = ? AND column_name = ?
                """)) {
            statement.setString(1, tableName);
            statement.setString(2, columnName);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getString(1);
            }
        }
    }

    private static String loadIndexDefinition(Connection connection, String indexName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT indexdef FROM pg_indexes WHERE schemaname = 'sendium' AND indexname = ?
                """)) {
            statement.setString(1, indexName);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getString(1);
            }
        }
    }

    private static int loadCount(Connection connection, String table) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            resultSet.next();
            return resultSet.getInt(1);
        }
    }
}
