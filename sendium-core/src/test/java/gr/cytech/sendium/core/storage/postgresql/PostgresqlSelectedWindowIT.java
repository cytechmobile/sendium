package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.outbound.OutboundWork.ExecutionId;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Set;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.INVALID_TRANSITION;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlSelectedWindowIT extends PostgresqlStorageITSupport {
    @Test
    void reducedCapacityRefillsOnlyTheRuntimeWindow() throws Exception {
        var expected = selectFive();
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 5);
             var selected = new PostgresqlSelectedRouterStore(pending, 2)) {
            pending.open();
            selected.open();
            assertThat(selected.selectToRouter(5)).isZero();
            var first = selected.take(Duration.ZERO).orElseThrow();
            var second = selected.take(Duration.ZERO).orElseThrow();
            assertThat(first.id()).isEqualTo(expected.getFirst());
            assertThat(second.id()).isEqualTo(expected.get(1));
            assertThat(selected.take(Duration.ZERO)).isEmpty();
            assertThat(count("message_source")).isEqualTo(5);
            selected.markRouted(first.id());
            assertThat(selected.take(Duration.ZERO).orElseThrow().id()).isEqualTo(expected.get(2));
        }
    }

    @Test
    void refillDoesNotHydrateSnapshotsBeyondFreeSlots() throws Exception {
        var ids = selectFive();
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 5);
             var selected = new PostgresqlSelectedRouterStore(pending, 2)) {
            pending.open(); // Validate all persisted input first, then inject a later read fault.
            corruptSnapshot(ids.getLast());
            selected.open();
            for (int index = 0; index < 3; index++) {
                var taken = selected.take(Duration.ZERO).orElseThrow();
                assertThat(taken.id()).isEqualTo(ids.get(index));
                selected.markRouted(taken.id());
            }
            // Return the valid ready checkpoint before looking beyond the current window.
            var fourth = selected.take(Duration.ZERO).orElseThrow();
            assertThat(fourth.id()).isEqualTo(ids.get(3));
            selected.markRouted(fourth.id());
            assertThatThrownBy(() -> selected.take(Duration.ZERO)).isInstanceOfSatisfying(
                    gr.cytech.sendium.core.storage.OutboundStorageException.class,
                    failure -> assertThat(failure.reason()).isEqualTo(UNAVAILABLE));
        }
    }

    @Test
    void startupValidatesCorruptCheckpointBeyondTheFirstWindow() throws Exception {
        var ids = selectFive();
        corruptSnapshot(ids.getLast());
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 5)) {
            assertReason(pending::open, UNAVAILABLE);
            assertThat(count("message_source")).isEqualTo(5);
            assertThat(count("message_execution")).isEqualTo(5);
        }
    }

    @Test
    void completionRequiresPendingCleanupAndReconcilesUnknownCommit() throws Exception {
        for (var failure : new FaultDataSource.Failure[]{FaultDataSource.Failure.BEFORE_COMMIT, FaultDataSource.Failure.AFTER_COMMIT}) {
            var faults = configure(new FaultDataSource());
            var source = source();
            ExecutionId id;
            try (var pending = new PostgresqlPendingMessageStore(faults, 1);
                 var selected = new PostgresqlSelectedRouterStore(pending, 1)) {
                pending.open();
                selected.open();
                pending.admit(source, message(source, "retained"));
                selected.selectToRouter(1);
                id = selected.take(Duration.ZERO).orElseThrow().id();
                assertReason(() -> selected.complete(id), INVALID_TRANSITION);
                faults.next.set(failure);
                assertReason(() -> pending.complete(Set.of(source)), UNAVAILABLE);
                int retained = failure == FaultDataSource.Failure.BEFORE_COMMIT ? 1 : 0;
                assertThat(count("message_source")).isEqualTo(retained);
                assertThat(count("message_execution")).isEqualTo(retained);
            }
            try (var pending = new PostgresqlPendingMessageStore(dataSource, 1);
                 var selected = new PostgresqlSelectedRouterStore(pending, 1)) {
                pending.open();
                selected.open();
                if (failure == FaultDataSource.Failure.BEFORE_COMMIT) {
                    assertThat(selected.take(Duration.ZERO).orElseThrow().id()).isEqualTo(id);
                }
                pending.complete(Set.of(source));
                selected.complete(id);
                selected.complete(id);
                assertThat(count("message_execution")).isZero();
            }
        }
    }

    private static java.util.List<ExecutionId> selectFive() throws Exception {
        var ids = new ArrayList<ExecutionId>();
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 5);
             var selected = new PostgresqlSelectedRouterStore(pending, 5)) {
            pending.open();
            selected.open();
            for (int index = 0; index < 5; index++) {
                var source = source();
                pending.admit(source, message(source, "selected-" + index));
            }
            assertThat(selected.selectToRouter(5)).isEqualTo(5);
            for (int index = 0; index < 5; index++) {
                ids.add(selected.take(Duration.ZERO).orElseThrow().id());
            }
        }
        return ids;
    }

    private static void corruptSnapshot(ExecutionId id) throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(
                "UPDATE sendium.message_execution SET selected_snapshot = ? WHERE execution_id = ?")) {
            statement.setBytes(1, new byte[]{0});
            statement.setObject(2, id.value());
            assertThat(statement.executeUpdate()).isOne();
        }
    }
}
