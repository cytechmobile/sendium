package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.ExecutionId;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.SelectedRouterStore;
import gr.cytech.sendium.core.storage.memory.MemoryRoutedWorkStore;
import gr.cytech.sendium.core.storage.memory.MemorySelectedRouterStore;
import gr.cytech.sendium.core.storage.pending.PendingMessageData;
import gr.cytech.sendium.core.worker.MessageState;
import gr.cytech.sendium.core.worker.PostgresqlDlrStorage;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.part;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlStorageITSupport.message;
import static org.assertj.core.api.Assertions.assertThat;

/** Offline application, whole-database logical backup, isolated restore with the same compatible binary. */
@Timeout(90)
class PostgresqlBackupRestoreIT {
    @TempDir Path root;

    @ParameterizedTest
    @ValueSource(strings = {"postgresql/memory/memory", "postgresql/postgresql/memory",
        "postgresql/memory/postgresql", "postgresql/postgresql/postgresql"})
    void restoresStoppedConsistentDatabase(String profile) throws Exception {
        try (var postgres = new PostgreSQLContainer("postgres:17-alpine")
                .withDatabaseName("source").withUsername("sendium").withPassword("sendium-test")) {
            postgres.start();
            var original = source(postgres, "source");
            var flyway = Flyway.configure().dataSource(original).schemas("sendium").defaultSchema("sendium")
                    .locations("classpath:db/sendium/postgresql").load();
            flyway.migrate();
            ExecutionId routedId;
            String receiptId = UUID.randomUUID().toString();
            try (var before = coordinator(original, profile)) {
                before.start();
                for (int index = 1; index <= 3; index++) {
                    var id = new SourceId(new UUID(0, index));
                    before.accept(id, message(id, "ordinary-" + index));
                }
                var part = part(2, 1, "A");
                var firstPart = new SourceId(UUID.fromString(part.serial));
                before.acceptPart(firstPart, part, Duration.ofMinutes(10));
                before.selectToRouter(1);
                var selected = before.takeForRouting(Duration.ZERO).orElseThrow();
                selected.message().body = "recorded assignment";
                routedId = before.recordToRouted(selected, new Destination<>("old-provider", selected.message())).id();
                before.selectToRouter(1); // Retain both selected and unselected ordinary ownership.
                var state = new MessageState(receiptId, "account", "system", "sender", "recipient", "https://callback.test");
                state.setDeliveryChannel(MessageState.DeliveryChannel.HTTP);
                new PostgresqlDlrStorage(original).recordProviderAccepted(state, "provider", "backup-proof");
            }
            // No Sendium writer/owner is running during pg_dump. Never remove the original database.
            assertThat(count(original, "message_source")).isEqualTo(4);
            var dump = postgres.execInContainer("pg_dump", "--username=sendium", "--format=custom",
                    "--file=/tmp/sendium-qualification.dump", "source");
            assertThat(dump.getExitCode()).withFailMessage(dump.getStderr()).isZero();
            Path backup = root.resolve("sendium.dump");
            postgres.copyFileFromContainer("/tmp/sendium-qualification.dump", backup.toString());
            assertThat(Files.size(backup)).isPositive();
            assertThat(postgres.execInContainer("createdb", "--username=sendium", "restored").getExitCode()).isZero();
            var restore = postgres.execInContainer("pg_restore", "--username=sendium", "--exit-on-error",
                    "--dbname=restored", "/tmp/sendium-qualification.dump");
            assertThat(restore.getExitCode()).withFailMessage(restore.getStderr()).isZero();
            var restored = source(postgres, "restored");
            var restoredFlyway = Flyway.configure().dataSource(restored).schemas("sendium").defaultSchema("sendium")
                    .locations("classpath:db/sendium/postgresql").load();
            restoredFlyway.validate();
            assertThat(restoredFlyway.migrate().migrationsExecuted).isZero();
            assertThat(count(restored, "message_source")).isEqualTo(4);
            assertThat(new PostgresqlDlrStorage(restored).getState(receiptId)).isPresent();
            assertThat(count(restored, "provider_correlation")).isOne();
            try (var after = coordinator(restored, profile)) {
                after.start();
                if (profile.endsWith("postgresql")) {
                    var work = after.takeFromRouted("old-provider", Duration.ZERO).orElseThrow();
                    assertThat(work.id()).isEqualTo(routedId);
                    assertThat(work.message().body).isEqualTo("recorded assignment");
                    after.complete(work.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
                }
                var secondPart = part(2, 2, "B");
                var second = new SourceId(UUID.fromString(secondPart.serial));
                after.acceptPart(second, secondPart, Duration.ofMinutes(10));
                after.pendingMultipartRecovery().orElseThrow().accepted(second);
                for (int cycle = 0; cycle < 10 && count(restored, "message_source") != 0; cycle++) {
                    after.selectToRouter(2);
                    for (int item = 0; item < 2; item++) {
                        var next = after.takeForRouting(Duration.ZERO);
                        if (next.isPresent()) {
                            var selected = next.orElseThrow();
                            after.recordToRouted(selected, new Destination<>("new-provider", selected.message()));
                        }
                    }
                    for (int item = 0; item < 4; item++) {
                        var next = after.takeFromRouted("new-provider", Duration.ZERO);
                        if (next.isPresent()) {
                            after.complete(next.orElseThrow().id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
                        }
                    }
                }
                for (String table : new String[]{"message_source", "message_execution", "message_execution_source", "multipart_group", "multipart_member"}) {
                    assertThat(count(restored, table)).as(table).isZero();
                }
                assertThat(new PostgresqlDlrStorage(restored).getState(receiptId)).isPresent();
            }
            assertThat(count(original, "message_source")).isEqualTo(4);
            System.out.println("postgresqlQualification|success|case:backupRestore|profile:" + profile +
                    "|backupBytes:" + Files.size(backup) + "|remainingSources:0|retainedDlr:1|originalSources:4");
        }
    }

    private static PGSimpleDataSource source(PostgreSQLContainer postgres, String database) {
        var source = new PGSimpleDataSource();
        source.setURL(postgres.getJdbcUrl());
        source.setDatabaseName(database);
        source.setUser(postgres.getUsername());
        source.setPassword(postgres.getPassword());
        return source;
    }

    private static DefaultOutboundCoordinator<StandardMessage> coordinator(PGSimpleDataSource source, String profile) {
        var pending = new PostgresqlPendingMessageStore(source, 10);
        SelectedRouterStore<StandardMessage> selected = profile.startsWith("postgresql/postgresql/") ?
                new PostgresqlSelectedRouterStore(pending, 2) : new MemorySelectedRouterStore<>(pending, 2);
        var routed = profile.endsWith("postgresql") ? new PostgresqlRoutedWorkStore(pending, 10, 2) :
                new MemoryRoutedWorkStore<>(10, message -> PendingMessageData.capture(message).restore());
        return new DefaultOutboundCoordinator<>(pending, selected, routed, 2);
    }

    private static int count(PGSimpleDataSource source, String table) throws Exception {
        try (var connection = source.getConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT count(*) FROM sendium." + table)) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
