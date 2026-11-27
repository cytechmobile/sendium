package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundDlrPolicy;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.Selected;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.outbound.OutboundWork.WorkId;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlSelectedProfileTest {
    @Test
    void volatileRoutingRestartsFromSelection() throws Exception {
        try (var database = new PostgresqlPendingTestSupport()) {
            database.migrate();
            var profile = new MessageStorageProfile("postgresql", "postgresql", "memory");
            var config = new SmallRyeConfigBuilder().build();
            var source = new SourceId(UUID.randomUUID());
            Selected<StandardMessage> committed;
            WorkId oldWork;
            try (var before = StandaloneOutboundPipeline.coordinator(
                    profile, config, null, OutboundDlrPolicy.UNRESTRICTED, database.source)) {
                var message = new StandardMessage();
                message.serial = source.value().toString();
                message.body = "committed selection";
                before.accept(source, message);
                assertThat(before.selectToRouter(1)).isOne();
                committed = before.takeForRouting(Duration.ZERO).orElseThrow();
                committed.message().body = "volatile routed projection";
                var work = before.recordToRouted(committed, new Destination<>("old-provider", committed.message()));
                oldWork = work.id();
                var taken = before.takeFromRouted("old-provider", Duration.ZERO).orElseThrow();
                assertThat(taken.message().body).isEqualTo("volatile routed projection");
                before.returnToRouted(taken);
            }
            try (var after = StandaloneOutboundPipeline.coordinator(
                    profile, config, null, OutboundDlrPolicy.UNRESTRICTED, database.source)) {
                assertThat(after.isReady()).isTrue();
                assertThat(after.selectToRouter(1)).isZero();
                var selected = after.takeForRouting(Duration.ZERO).orElseThrow();
                assertThat(selected.id()).isEqualTo(committed.id());
                assertThat(selected.sources()).containsExactly(source);
                assertThat(selected.message().body).isEqualTo("committed selection");
                assertThat(after.takeFromRouted("old-provider", Duration.ZERO)).isEmpty();
                var rerouted = after.recordToRouted(selected, new Destination<>("new-provider", selected.message()));
                assertThat(rerouted.id()).isNotEqualTo(oldWork);
                var taken = after.takeFromRouted("new-provider", Duration.ZERO).orElseThrow();
                after.complete(taken.id(), CompletableFuture.completedFuture(null)).toCompletableFuture().join();
                assertThat(database.retained()).isZero();
                try (var connection = database.source.getConnection(); var statement = connection.createStatement();
                     var row = statement.executeQuery("SELECT count(*) FROM sendium.message_execution")) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getInt(1)).isZero();
                }
            }
        }
    }
}
