package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundDlrPolicy;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.ExecutionId;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNSUPPORTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlRoutedProfileTest {
    @Test
    void rejectsSelectedDowngradeWhileAssignmentRetainsSnapshot() throws Exception {
        try (var database = new PostgresqlPendingTestSupport()) {
            database.migrate();
            var config = new SmallRyeConfigBuilder().build();
            var profile = new MessageStorageProfile("postgresql", "postgresql", "postgresql");
            try (var before = StandaloneOutboundPipeline.coordinator(
                    profile, config, null, OutboundDlrPolicy.UNRESTRICTED, database.source)) {
                var source = new SourceId(UUID.randomUUID());
                var message = new StandardMessage();
                message.serial = source.value().toString();
                before.accept(source, message);
                before.selectToRouter(1);
                var selected = before.takeForRouting(Duration.ZERO).orElseThrow();
                before.recordToRouted(selected, new Destination<>("provider", selected.message()));
            }
            assertThatThrownBy(() -> {
                try (var downgraded = StandaloneOutboundPipeline.coordinator(
                        new MessageStorageProfile("postgresql", "memory", "postgresql"),
                        config, null, OutboundDlrPolicy.UNRESTRICTED, database.source)) {
                    assertThat(downgraded.isReady()).isTrue();
                }
            }).isInstanceOfSatisfying(OutboundStorageException.class,
                    failure -> assertThat(failure.reason()).isEqualTo(UNSUPPORTED));
            assertThat(database.retained()).isOne();
            try (var recovered = StandaloneOutboundPipeline.coordinator(
                    profile, config, null, OutboundDlrPolicy.UNRESTRICTED, database.source)) {
                var taken = recovered.takeFromRouted("provider", Duration.ZERO).orElseThrow();
                recovered.complete(taken.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
                assertThat(database.retained()).isZero();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "postgresql"})
    void restoresRecordedAssignment(String selectedBackend) throws Exception {
        try (var database = new PostgresqlPendingTestSupport()) {
            database.migrate();
            var profile = new MessageStorageProfile("postgresql", selectedBackend, "postgresql");
            var config = new SmallRyeConfigBuilder().build();
            var source = new SourceId(UUID.randomUUID());
            ExecutionId id;
            try (var before = StandaloneOutboundPipeline.coordinator(
                    profile, config, null, OutboundDlrPolicy.UNRESTRICTED, database.source)) {
                var message = new StandardMessage();
                message.serial = source.value().toString();
                message.body = "accepted";
                before.accept(source, message);
                before.selectToRouter(1);
                var selected = before.takeForRouting(Duration.ZERO).orElseThrow();
                selected.message().body = "recorded routed snapshot";
                id = before.recordToRouted(selected, new Destination<>("original-provider", selected.message())).id();
                var taken = before.takeFromRouted("original-provider", Duration.ZERO).orElseThrow();
                taken.message().body = "volatile retry";
                before.returnToRouted(taken);
            }
            try (var after = StandaloneOutboundPipeline.coordinator(
                    profile, config, null, OutboundDlrPolicy.UNRESTRICTED, database.source)) {
                assertThat(after.isReady()).isTrue();
                assertThat(after.selectToRouter(1)).isZero();
                assertThat(after.takeForRouting(Duration.ZERO)).isEmpty();
                assertThat(after.takeFromRouted("changed-provider", Duration.ZERO)).isEmpty();
                var taken = after.takeFromRouted("original-provider", Duration.ZERO).orElseThrow();
                assertThat(taken.id()).isEqualTo(id);
                assertThat(taken.message().body).isEqualTo("recorded routed snapshot");
                after.complete(id, CompletableFuture.completedFuture(null)).toCompletableFuture().join();
                assertThat(database.retained()).isZero();
                try (var connection = database.source.getConnection(); var statement = connection.createStatement();
                     var row = statement.executeQuery("SELECT count(*) FROM sendium.message_execution")) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getInt(1)).isZero();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "postgresql"})
    void rejectsDowngradeWithOutstandingAssignments(String selectedBackend) throws Exception {
        try (var database = new PostgresqlPendingTestSupport()) {
            database.migrate();
            var config = new SmallRyeConfigBuilder().build();
            try (var before = StandaloneOutboundPipeline.coordinator(
                    new MessageStorageProfile("postgresql", selectedBackend, "postgresql"),
                    config, null, OutboundDlrPolicy.UNRESTRICTED, database.source)) {
                var source = new SourceId(UUID.randomUUID());
                var message = new StandardMessage();
                message.serial = source.value().toString();
                before.accept(source, message);
                before.selectToRouter(1);
                var selected = before.takeForRouting(Duration.ZERO).orElseThrow();
                before.recordToRouted(selected, new Destination<>("provider", selected.message()));
            }
            assertThatThrownBy(() -> StandaloneOutboundPipeline.coordinator(
                    new MessageStorageProfile("postgresql", selectedBackend, "memory"),
                    config, null, OutboundDlrPolicy.UNRESTRICTED, database.source))
                    .isInstanceOfSatisfying(OutboundStorageException.class,
                            failure -> assertThat(failure.reason()).isEqualTo(UNSUPPORTED));
            assertThat(database.retained()).isOne();
            // The rejected startup must neither consume the assignment nor retain the owner lock.
            try (var recovered = StandaloneOutboundPipeline.coordinator(
                    new MessageStorageProfile("postgresql", selectedBackend, "postgresql"),
                    config, null, OutboundDlrPolicy.UNRESTRICTED, database.source)) {
                assertThat(recovered.takeFromRouted("provider", Duration.ZERO)).isPresent();
            }
        }
    }
}
