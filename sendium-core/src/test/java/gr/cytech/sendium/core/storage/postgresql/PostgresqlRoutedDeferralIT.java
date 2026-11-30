package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundDlrPolicy;
import gr.cytech.sendium.core.outbound.OutboundWork.Assignment;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.SelectionId;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.outbound.OutboundWork.WorkId;
import gr.cytech.sendium.core.storage.memory.MemorySelectedRouterStore;
import gr.cytech.sendium.core.worker.MemoryDlrReservations;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlRoutedDeferralIT extends PostgresqlStorageITSupport {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eligibleWorkBeyondBlockedWindow(boolean disabled) throws Exception {
        WorkId eligible;
        WorkId smaller;
        WorkId blocked;
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 16);
             var routed = new PostgresqlRoutedWorkStore(pending, 16, 2)) {
            pending.open();
            routed.open();
            blocked = seed(pending, routed, 3);
            seed(pending, routed, 3);
            smaller = seed(pending, routed, 1);
            eligible = seed(pending, routed, 0);
        }
        var owner = new MemoryDlrReservations(2);
        OutboundDlrPolicy policy = disabled ? OutboundDlrPolicy.DISABLED : owner;
        var pending = new PostgresqlPendingMessageStore(dataSource, 16);
        var routed = new PostgresqlRoutedWorkStore(pending, 16, 2);
        try (var coordinator = new DefaultOutboundCoordinator<>(pending, new MemorySelectedRouterStore<>(pending, 2),
                routed, 2, policy)) {
            coordinator.start();
            assertThat(coordinator.enforcesDlrPolicy(policy)).isTrue();
            var seen = new HashSet<WorkId>();
            for (int cycle = 0; cycle < 10; cycle++) {
                var next = coordinator.takeFromRouted("provider", Duration.ZERO);
                if (next.isPresent()) {
                    var taken = next.orElseThrow();
                    seen.add(taken.id());
                    coordinator.complete(taken.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
                }
                assertThat(size(routed, "active")).isLessThanOrEqualTo(2);
                assertThat(size(coordinator, "selections")).isLessThanOrEqualTo(2);
                assertThat(size(coordinator, "executions")).isLessThanOrEqualTo(2);
            }
            assertThat(seen).contains(eligible).doesNotContain(blocked);
            if (disabled) {
                assertThat(seen).doesNotContain(smaller);
            } else {
                assertThat(seen).contains(smaller);
            }
            assertThat(routed.sourcesFor(blocked)).hasSize(3);
            assertThat(count("message_source")).isEqualTo(disabled ? 7 : 6);
        }
    }

    @Test
    void deferredProjectionResetsToRecordedSnapshotAndSurvivesRestart() throws Exception {
        WorkId id;
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var routed = new PostgresqlRoutedWorkStore(pending, 2, 1)) {
            pending.open();
            routed.open();
            id = routed.record(PostgresqlRoutedRecoveryIT.admit(pending, "committed")).id();
            var taken = routed.take("provider", Duration.ZERO).orElseThrow();
            taken.message().body = "discard on defer";
            routed.defer(taken);
            assertThat(size(routed, "active")).isZero();
            assertThatThrownBy(() -> routed.defer(taken)).isInstanceOf(RuntimeException.class);
            var next = routed.take("provider", Duration.ZERO).orElseThrow();
            assertThat(next.message().body).isEqualTo("committed");
            routed.defer(next);
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var routed = new PostgresqlRoutedWorkStore(pending, 2, 1)) {
            pending.open();
            routed.open();
            assertThat(routed.take("provider", Duration.ZERO).orElseThrow().id()).isEqualTo(id);
            assertThat(count("message_source")).isOne();
        }
    }

    private static WorkId seed(PostgresqlPendingMessageStore pending, PostgresqlRoutedWorkStore routed, int dlrSources) {
        var sources = new HashSet<SourceId>();
        StandardMessage projection = null;
        for (int index = 0; index < Math.max(1, dlrSources); index++) {
            var source = source();
            var message = message(source, "retained");
            if (dlrSources > 0) {
                message.dlrReturnMetadata = DlrReturnMetadata.http("account", "sender", "recipient", "https://callback.test");
            }
            pending.admit(source, message);
            sources.add(source);
            projection = message;
        }
        return routed.record(new Assignment<>(new SelectionId(UUID.randomUUID()), sources, new Destination<>("provider", projection))).id();
    }

    private static int size(Object object, String name) throws Exception {
        var field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return ((Map<?, ?>) field.get(object)).size();
    }
}
