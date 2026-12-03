package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundWork.Assignment;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.SelectionId;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.outbound.OutboundWork.WorkId;
import gr.cytech.sendium.core.storage.SelectedRouterStore;
import gr.cytech.sendium.core.storage.memory.MemorySelectedRouterStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.INVALID_TRANSITION;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.accept;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.part;

class PostgresqlRoutedRecoveryIT extends PostgresqlStorageITSupport {
    @Test
    void unknownCommitReturnsOriginalWork() throws Exception {
        var faults = configure(new FaultDataSource());
        Assignment<StandardMessage> assignment;
        WorkId committed;
        try (var pending = new PostgresqlPendingMessageStore(faults, 1);
             var routed = new PostgresqlRoutedWorkStore(pending, 1)) {
            pending.open();
            routed.open();
            assignment = admit(pending, "original");
            faults.next.set(FaultDataSource.Failure.AFTER_COMMIT);
            assertReason(() -> routed.record(assignment), UNAVAILABLE);
            committed = retainedWork();
            assertReason(() -> routed.record(assignment), UNAVAILABLE);
            assertThat(faults.borrows).hasValue(1);
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1);
             var routed = new PostgresqlRoutedWorkStore(pending, 1)) {
            pending.open();
            routed.open();
            assignment.destination().message().body = "must not replace committed snapshot";
            assertThat(routed.record(assignment).id()).isEqualTo(committed);
            var restored = routed.take("provider", Duration.ZERO).orElseThrow();
            assertThat(restored.id()).isEqualTo(committed);
            assertThat(restored.message().body).isEqualTo("original");
            assertThat(routed.sourcesFor(committed)).isEqualTo(assignment.sources());
            assertThat(routed.take("provider", Duration.ZERO)).isEmpty();
        }
    }

    @Test
    void rolledBackAssignmentPreservesReadySources() {
        var faults = configure(new FaultDataSource());
        Assignment<StandardMessage> assignment;
        try (var pending = new PostgresqlPendingMessageStore(faults, 1);
             var routed = new PostgresqlRoutedWorkStore(pending, 1)) {
            pending.open();
            routed.open();
            assignment = admit(pending, "original");
            faults.next.set(FaultDataSource.Failure.BEFORE_COMMIT);
            assertReason(() -> routed.record(assignment), UNAVAILABLE);
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1);
             var routed = new PostgresqlRoutedWorkStore(pending, 1)) {
            pending.open();
            routed.open();
            assertThat(routed.record(assignment).selection()).isEqualTo(assignment.selection());
        }
    }

    @ParameterizedTest
    @EnumSource(value = CleanupCut.class)
    void terminalRecoveryDoesNotResend(CleanupCut cut) throws Exception {
        var faults = configure(new FaultDataSource());
        try (var pending = new PostgresqlPendingMessageStore(faults, 1);
             var routed = new PostgresqlRoutedWorkStore(pending, 1)) {
            pending.open();
            routed.open();
            var assignment = admit(pending, "terminal");
            routed.record(assignment);
            var taken = routed.take("provider", Duration.ZERO).orElseThrow();
            if (cut == CleanupCut.UNKNOWN_TERMINAL_COMMIT) {
                faults.next.set(FaultDataSource.Failure.AFTER_COMMIT);
                assertReason(() -> routed.complete(taken.id()), UNAVAILABLE);
            } else {
                var completed = routed.complete(taken.id());
                if (cut == CleanupCut.ROLLBACK_SOURCE_DELETE || cut == CleanupCut.UNKNOWN_SOURCE_DELETE) {
                    faults.next.set(cut == CleanupCut.ROLLBACK_SOURCE_DELETE ?
                            FaultDataSource.Failure.BEFORE_COMMIT : FaultDataSource.Failure.AFTER_COMMIT);
                    assertReason(() -> pending.complete(completed.sources()), UNAVAILABLE);
                } else if (cut == CleanupCut.AFTER_SOURCE_DELETE) {
                    pending.complete(completed.sources());
                    assertThat(routed.complete(taken.id())).isEqualTo(completed);
                }
            }
        }
        var pending = new PostgresqlPendingMessageStore(dataSource, 1);
        try (var coordinator = new DefaultOutboundCoordinator<>(pending, new MemorySelectedRouterStore<>(pending, 1),
                new PostgresqlRoutedWorkStore(pending, 1))) {
            coordinator.start();
            assertThat(coordinator.takeFromRouted("provider", Duration.ZERO)).isEmpty();
            assertThat(coordinator.selectToRouter(1)).isZero();
            assertThat(coordinator.takeForRouting(Duration.ZERO)).isEmpty();
            assertThat(count("message_source")).isZero();
            assertThat(count("message_execution")).isZero();
            assertThat(count("message_execution_source")).isZero();
        }
    }

    @Test
    void handoffMustSucceedBeforeTerminalAuthorization() throws Exception {
        var pending = new PostgresqlPendingMessageStore(dataSource, 1);
        var routed = new PostgresqlRoutedWorkStore(pending, 1);
        try (var coordinator = new DefaultOutboundCoordinator<>(pending, new PostgresqlSelectedRouterStore(pending, 1), routed)) {
            coordinator.start();
            SourceId source = source();
            coordinator.accept(source, message(source, "handoff"));
            coordinator.selectToRouter(1);
            var selected = coordinator.takeForRouting(Duration.ZERO).orElseThrow();
            var recorded = coordinator.recordToRouted(selected, new Destination<>("provider", selected.message()));
            coordinator.takeFromRouted("provider", Duration.ZERO).orElseThrow();
            var handoff = new CompletableFuture<Void>();
            var completion = coordinator.complete(recorded.id(), handoff);
            assertThat(completion.toCompletableFuture()).isNotDone();
            assertThat(status()).isEqualTo("DESTINATION_ASSIGNED");
            assertReason(() -> pending.complete(Set.of(source)), INVALID_TRANSITION);
            handoff.completeExceptionally(new IllegalStateException("handoff unavailable"));
            assertThatThrownBy(() -> completion.toCompletableFuture().join()).hasCauseInstanceOf(IllegalStateException.class);
            assertThat(status()).isEqualTo("DESTINATION_ASSIGNED");
            assertThat(count("message_source")).isOne();
            coordinator.complete(recorded.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
            assertThat(count("message_source")).isZero();
            assertThat(count("message_execution")).isZero();
        }
    }

    @Test
    void corruptionBeyondInitialDestinationWindowRejectsStartup() throws Exception {
        WorkId last = null;
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4);
             var routed = new PostgresqlRoutedWorkStore(pending, 4, 1)) {
            pending.open();
            routed.open();
            for (int index = 0; index < 4; index++) {
                last = routed.record(admit(pending, "snapshot-" + index)).id();
            }
        }
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(
                "UPDATE sendium.message_execution SET routed_snapshot = ? WHERE work_id = ?")) {
            statement.setBytes(1, new byte[]{0});
            statement.setObject(2, last.value());
            assertThat(statement.executeUpdate()).isOne();
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4)) {
            assertReason(pending::open, UNAVAILABLE);
            assertThat(count("message_source")).isEqualTo(4);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void multipartRoutedRecoveryRetainsAndCleansDuplicates(boolean durableSelected) throws Exception {
        WorkId id;
        Set<SourceId> sources;
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3);
             SelectedRouterStore<StandardMessage> selected = durableSelected ?
                     new PostgresqlSelectedRouterStore(pending, 1) : new MemorySelectedRouterStore<>(pending, 1);
             var routed = new PostgresqlRoutedWorkStore(pending, 3)) {
            pending.open();
            selected.open();
            routed.open();
            var first = accept(pending, part(2, 1, "A"));
            var duplicate = accept(pending, part(2, 1, "not reassembled"));
            var second = accept(pending, part(2, 2, "B"));
            pending.makeMultipartReady(Set.of(first.source(), second.source()));
            selected.selectToRouter(1);
            var taken = selected.take(Duration.ZERO).orElseThrow();
            sources = Set.of(first.source(), duplicate.source(), second.source());
            assertThat(taken.sources()).isEqualTo(sources);
            taken.message().body = "routed AB";
            id = routed.record(new Assignment<>(taken.id(), taken.sources(), new Destination<>("provider", taken.message()))).id();
            // Simulate replacement before markRouted: the committed assignment still outranks selection.
        }
        var pending = new PostgresqlPendingMessageStore(dataSource, 3);
        var routed = new PostgresqlRoutedWorkStore(pending, 3);
        try (var coordinator = new DefaultOutboundCoordinator<>(pending,
                durableSelected ? new PostgresqlSelectedRouterStore(pending, 1) : new MemorySelectedRouterStore<>(pending, 1), routed)) {
            coordinator.start();
            assertThat(coordinator.selectToRouter(1)).isZero();
            assertThat(coordinator.takeForRouting(Duration.ZERO)).isEmpty();
            var restored = coordinator.takeFromRouted("provider", Duration.ZERO).orElseThrow();
            assertThat(restored.id()).isEqualTo(id);
            assertThat(restored.message().body).isEqualTo("routed AB");
            assertThat(routed.sourcesFor(id)).isEqualTo(sources);
            coordinator.complete(id, CompletableFuture.completedStage(null)).toCompletableFuture().join();
            assertThat(count("message_source")).isZero();
            assertThat(count("message_execution")).isZero();
            assertThat(count("message_execution_source")).isZero();
            assertThat(count("multipart_member")).isZero();
            assertThat(count("multipart_group")).isZero();
        }
    }

    @Test
    void cleanedReceiptRetainsIdentityUntilForget() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1);
             var routed = new PostgresqlRoutedWorkStore(pending, 1)) {
            pending.open();
            routed.open();
            var assignment = admit(pending, "cleanup receipt");
            var recorded = routed.record(assignment);
            routed.take("provider", Duration.ZERO).orElseThrow();
            var completed = routed.complete(recorded.id());
            pending.complete(completed.sources());
            assertThat(routed.complete(recorded.id())).isEqualTo(completed);
            assertThat(routed.record(assignment).id()).isEqualTo(recorded.id());
            assertThat(routed.take("provider", Duration.ZERO)).isEmpty();
            var source = completed.sources().iterator().next();
            assertReason(() -> pending.admit(source, message(source, "too early")), INVALID_TRANSITION);
            pending.complete(completed.sources());
            assertThat(count("message_source")).isZero();
            routed.forget(completed.selection());
            // Once every stage has forgotten this identity, normal acceptance can use it again.
            pending.admit(source, message(source, "new lifetime"));
            assertThat(pending.find(source).orElseThrow().body).isEqualTo("new lifetime");
        }
    }

    @Test
    void forgettingRequiresCommittedSelectedCleanup() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1);
             var selected = new PostgresqlSelectedRouterStore(pending, 1);
             var routed = new PostgresqlRoutedWorkStore(pending, 1)) {
            pending.open();
            selected.open();
            routed.open();
            var source = source();
            pending.admit(source, message(source, "retained selection"));
            selected.selectToRouter(1);
            var take = selected.take(Duration.ZERO).orElseThrow();
            routed.record(new Assignment<>(take.id(), take.sources(), new Destination<>("provider", take.message())));
            selected.markRouted(take.id());
            var taken = routed.take("provider", Duration.ZERO).orElseThrow();
            pending.complete(routed.complete(taken.id()).sources());
            assertReason(() -> routed.forget(take.id()), INVALID_TRANSITION);
            selected.complete(take.id());
            selected.complete(take.id());
            routed.forget(take.id());
            assertThat(count("message_execution")).isZero();
        }
    }

    @Test
    void corruptedCleanupReceiptCannotDeleteUnrelatedAcceptedWork() throws Exception {
        SourceId unrelated;
        WorkId completedId;
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var routed = new PostgresqlRoutedWorkStore(pending, 2)) {
            pending.open();
            routed.open();
            var assignment = admit(pending, "complete");
            completedId = routed.record(assignment).id();
            routed.take("provider", Duration.ZERO).orElseThrow();
            pending.complete(routed.complete(completedId).sources());
            unrelated = source();
            pending.admit(unrelated, message(unrelated, "must survive"));
        }
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                UPDATE sendium.message_execution SET cleanup_sources = array_append(cleanup_sources, ?) WHERE work_id = ?
                """)) {
            statement.setObject(1, unrelated.value());
            statement.setObject(2, completedId.value());
            assertThat(statement.executeUpdate()).isOne();
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2)) {
            assertReason(pending::open, UNAVAILABLE);
            assertThat(count("message_source")).isOne();
            assertThat(count("message_execution")).isEqualTo(2);
        }
    }

    @Test
    void routedRefillHydratesOnlyFreeDestinationSlots() throws Exception {
        WorkId last;
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3);
             var routed = new PostgresqlRoutedWorkStore(pending, 3, 1)) {
            pending.open();
            routed.open();
            routed.record(admit(pending, "first"));
            routed.record(admit(pending, "second"));
            last = routed.record(admit(pending, "third")).id();
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3);
             var routed = new PostgresqlRoutedWorkStore(pending, 3, 1)) {
            pending.open();
            routed.open();
            try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(
                    "UPDATE sendium.message_execution SET routed_snapshot = ? WHERE work_id = ?")) {
                statement.setBytes(1, new byte[]{0});
                statement.setObject(2, last.value());
                statement.executeUpdate();
            }
            assertThat(routed.take("other-provider", Duration.ZERO)).isEmpty();
            var first = routed.take("provider", Duration.ZERO).orElseThrow();
            assertThat(first.message().body).isEqualTo("first");
            assertThat(routed.take("provider", Duration.ZERO)).isEmpty();
            routed.defer(first);
            var second = routed.take("provider", Duration.ZERO).orElseThrow();
            assertThat(second.message().body).isEqualTo("second");
            routed.defer(second);
            assertThatThrownBy(() -> routed.take("provider", Duration.ZERO))
                    .isInstanceOfSatisfying(gr.cytech.sendium.core.storage.OutboundStorageException.class,
                            failure -> assertThat(failure.reason()).isEqualTo(UNAVAILABLE));
            assertThat(count("message_source")).isEqualTo(3);
        }
    }

    static Assignment<StandardMessage> admit(PostgresqlPendingMessageStore pending, String body) {
        var source = source();
        var message = message(source, body);
        pending.admit(source, message);
        return new Assignment<>(new SelectionId(UUID.randomUUID()), Set.of(source), new Destination<>("provider", message));
    }

    private static WorkId retainedWork() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT work_id FROM sendium.message_execution WHERE status = 'DESTINATION_ASSIGNED'")) {
            assertThat(row.next()).isTrue();
            return new WorkId(row.getObject(1, UUID.class));
        }
    }

    private static String status() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT status FROM sendium.message_execution")) {
            assertThat(row.next()).isTrue();
            return row.getString(1);
        }
    }

    enum CleanupCut { AFTER_TERMINAL, UNKNOWN_TERMINAL_COMMIT, ROLLBACK_SOURCE_DELETE, UNKNOWN_SOURCE_DELETE, AFTER_SOURCE_DELETE }
}
