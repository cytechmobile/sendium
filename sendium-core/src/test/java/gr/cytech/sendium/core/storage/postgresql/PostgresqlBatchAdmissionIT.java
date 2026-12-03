package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static gr.cytech.sendium.core.storage.OutboundStage.State.FAILED;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.CAPACITY_EXCEEDED;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.INVALID_TRANSITION;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNSUPPORTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlBatchAdmissionIT extends PostgresqlStorageITSupport {
    @Test
    void commitsOrdinaryGroupOnce() throws Exception {
        var counter = configure(new JdbcOperationCounter());
        var requests = new ArrayList<Input>();
        for (int index = 0; index < 100; index++) {
            requests.add(input("ordinary-" + index, false));
        }
        try (var pending = new PostgresqlPendingMessageStore(counter, 100)) {
            pending.open();
            var before = counter.snapshot();
            var outcomes = admitGroup(pending, requests);
            var costs = counter.snapshot().since(before);
            assertThat(outcomes).extracting(Result::source).containsExactlyElementsOf(requests.stream().map(Input::source).toList());
            assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome.failure()).isNull());
            assertThat(count("message_source")).isEqualTo(100);
            assertThat(count("message_execution")).isEqualTo(100);
            assertThat(count("message_execution_source")).isEqualTo(100);
            assertThat(costs.commits()).as("one commit for the entire accepted source group").isOne();
        }
    }

    @Test
    void unknownCommitFailsCallersAndRecoversSources() throws Exception {
        var faults = configure(new FaultDataSource());
        var requests = List.of(input("first", false));
        try (var pending = new PostgresqlPendingMessageStore(faults, 2)) {
            pending.open();
            faults.next.set(FaultDataSource.Failure.AFTER_COMMIT);
            assertReason(() -> admitGroup(pending, requests), UNAVAILABLE);
            assertThat(pending.status().state()).isEqualTo(FAILED);
            assertReason(() -> pending.admit(source(), message(source(), "unavailable")), UNAVAILABLE);
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2)) {
            pending.open();
            assertThat(pending.find(requests.getFirst().source()).orElseThrow().body).isEqualTo("first");
            assertThat(admitGroup(pending, requests)).allSatisfy(outcome -> assertThat(outcome.failure()).isNull());
            assertThat(count("message_source")).isOne();
            assertThat(count("message_execution")).isOne();
        }
    }

    @Test
    void duplicateReplayDoesNotConsumeCapacity() throws Exception {
        var first = input("original", false);
        var replay = new Input(first.source(), message(first.source(), "ignored-replay"), true);
        replay.message().priority = 0;
        var excess = input("excess", false);
        excess.message().priority = 0;
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1)) {
            pending.open();
            var outcomes = admitGroup(pending, List.of(first, replay, excess, replay));
            assertThat(outcomes).extracting(Result::source).containsExactly(first.source(), first.source(), excess.source(), first.source());
            assertThat(outcomes.get(0).failure()).isNull();
            assertThat(outcomes.get(1).failure()).isNull();
            assertThat(outcomes.get(2).failure().reason()).isEqualTo(CAPACITY_EXCEEDED);
            assertThat(outcomes.get(3).failure()).isNull();
            assertThat(pending.find(first.source()).orElseThrow().body).isEqualTo("original");
            assertThat(admitGroup(pending, List.of(replay)).getFirst().failure()).isNull();
            assertThat(count("message_source")).isOne();
            assertThat(count("message_execution")).isOne();
            pending.complete(Set.of(first.source()));
            excess.message().priority = 2;
            assertThat(admitGroup(pending, List.of(excess)).getFirst().failure()).isNull();
        }
    }

    @Test
    void invalidEnvelopeDoesNotRejectValidPeers() throws Exception {
        var first = input("valid-first", false);
        var invalid = input("invalid", false);
        invalid.message().priority = 0;
        var held = input("valid-held", true);
        var repaired = new Input(invalid.source(), message(invalid.source(), "repaired"), false);
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4)) {
            pending.open();
            var outcomes = admitGroup(pending, List.of(first, invalid, held, repaired));
            assertThat(outcomes.get(0).failure()).isNull();
            assertThat(outcomes.get(1).failure().reason()).isEqualTo(UNSUPPORTED);
            assertThat(outcomes.get(2).failure()).isNull();
            assertThat(outcomes.get(3).failure()).isNull();
            first.message().body = "caller-mutated";
            assertThat(pending.find(first.source()).orElseThrow().body).isEqualTo("valid-first");
            assertThat(pending.find(held.source()).orElseThrow().body).isEqualTo("valid-held");
            assertThat(pending.find(invalid.source()).orElseThrow().body).isEqualTo("repaired");
            assertThat(count("message_source")).isEqualTo(3);
            assertThat(count("message_execution")).isEqualTo(2);
            assertThat(count("message_execution_source")).isEqualTo(2);
        }
    }

    @ParameterizedTest
    @EnumSource(value = FaultDataSource.Failure.class, names = {"BEFORE_COMMIT", "AFTER_COMMIT"})
    void groupCommitFailuresNeverReturnPartialSuccess(FaultDataSource.Failure failure) throws Exception {
        var faults = configure(new FaultDataSource());
        var requests = List.of(input("ordinary", false), input("held", true), input("other", false));
        try (var pending = new PostgresqlPendingMessageStore(faults, 3)) {
            pending.open();
            faults.next.set(failure);
            assertReason(() -> admitGroup(pending, requests), UNAVAILABLE);
            assertThat(pending.status().state()).isEqualTo(FAILED);
            assertThat(count("message_source")).isEqualTo(failure == FaultDataSource.Failure.AFTER_COMMIT ? 3 : 0);
            assertThat(count("message_execution")).isEqualTo(failure == FaultDataSource.Failure.AFTER_COMMIT ? 2 : 0);
            assertThat(count("message_execution_source")).isEqualTo(failure == FaultDataSource.Failure.AFTER_COMMIT ? 2 : 0);
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3);
             var selected = new PostgresqlSelectedRouterStore(pending, 3)) {
            pending.open();
            selected.open();
            if (failure == FaultDataSource.Failure.AFTER_COMMIT) {
                for (var request : requests) {
                    assertThat(pending.find(request.source()).orElseThrow().body).isEqualTo(request.message().body);
                }
                assertThat(selected.selectToRouter(3)).isEqualTo(2);
                assertThat(selected.take(Duration.ZERO).orElseThrow().sources()).containsExactly(requests.getFirst().source());
                assertThat(selected.take(Duration.ZERO).orElseThrow().sources()).containsExactly(requests.get(2).source());
            } else {
                for (var request : requests) {
                    assertThat(pending.find(request.source())).isEmpty();
                }
                assertThat(selected.selectToRouter(3)).isZero();
            }
        }
    }

    @Test
    void sqlFailureRollsBackAllThreeInsertBatches() throws Exception {
        var requests = List.of(input("first", false), input("second", false));
        try {
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
                // Fail membership insertion after source and execution batches have executed.
                statement.execute("ALTER TABLE sendium.message_execution_source ADD CONSTRAINT admission_test_failure " +
                        "CHECK (source_id <> '" + requests.get(1).source().value() + "'::uuid)");
            }
            try (var pending = new PostgresqlPendingMessageStore(dataSource, 2)) {
                pending.open();
                assertReason(() -> admitGroup(pending, requests), UNAVAILABLE);
                assertThat(pending.status().state()).isEqualTo(FAILED);
                assertThat(count("message_source")).isZero();
                assertThat(count("message_execution")).isZero();
                assertThat(count("message_execution_source")).isZero();
            }
        } finally {
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
                statement.execute("ALTER TABLE sendium.message_execution_source DROP CONSTRAINT IF EXISTS admission_test_failure");
            }
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2)) {
            pending.open();
            assertThat(admitGroup(pending, requests)).allSatisfy(outcome -> assertThat(outcome.failure()).isNull());
        }
    }

    @Test
    void eligibilityRejectionDoesNotRejectValidPeers() throws Exception {
        var first = input("first", false);
        var invalid = input("invalid", false);
        var held = input("held", true);
        var last = input("last", false);
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4, message -> {
            if (message.body.equals("invalid") || message.body.equals("held")) {
                throw new IllegalArgumentException("injected invalid eligibility");
            }
            return Instant.MIN;
        })) {
            pending.open();
            var outcomes = admitGroup(pending, List.of(first, invalid, held, last));
            assertThat(outcomes.get(0).failure()).isNull();
            assertThat(outcomes.get(1).failure().reason()).isEqualTo(UNSUPPORTED);
            assertThat(outcomes.get(2).failure()).isNull();
            assertThat(outcomes.get(3).failure()).isNull();
            assertThat(count("message_source")).isEqualTo(3);
            assertThat(count("message_execution")).isEqualTo(2);
        }
    }

    @Test
    void terminalCleanupPrecedenceDoesNotRejectUnrelatedSources() throws Exception {
        var retained = input("terminal", false);
        var peer = input("peer", false);
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var routed = new PostgresqlRoutedWorkStore(pending, 2, 1)) {
            pending.open();
            routed.open();
            var assignment = PostgresqlRoutedRecoveryIT.admit(pending, "terminal");
            var work = routed.record(assignment);
            assertThat(routed.take("provider", Duration.ZERO).orElseThrow().id()).isEqualTo(work.id());
            routed.complete(work.id());
            pending.complete(assignment.sources());
            var original = assignment.sources().iterator().next();
            var replay = new Input(original, message(original, retained.message().body), false);
            var outcomes = admitGroup(pending, List.of(replay, peer));
            assertThat(outcomes.getFirst().failure().reason()).isEqualTo(INVALID_TRANSITION);
            assertThat(outcomes.get(1).failure()).isNull();
            assertThat(pending.find(original)).isEmpty();
            assertThat(pending.find(peer.source())).isPresent();
            routed.forget(assignment.selection());
        }
    }

    @Test
    void rejectsUnboundedOrEmptyGroupsBeforeDatabaseWork() throws Exception {
        var counter = configure(new JdbcOperationCounter());
        try (var pending = new PostgresqlPendingMessageStore(counter, 200)) {
            pending.open();
            var request = new PostgresqlAdmissionBatch.Request(source(), message(source(), "bounded"), false);
            var oversized = java.util.Collections.nCopies(101, request);
            var before = counter.snapshot();
            assertThatThrownBy(() -> PostgresqlAdmissionBatch.admit(pending, oversized)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> PostgresqlAdmissionBatch.admit(pending, List.of())).isInstanceOf(IllegalArgumentException.class);
            assertThat(counter.snapshot().since(before).sqlCalls()).isZero();
            assertThat(counter.snapshot().since(before).commits()).isZero();
            assertThat(count("message_source")).isZero();
        }
    }

    @Test
    void heldOnlyGroupHasNoReadyExecutionAndRecoversCapacity() throws Exception {
        var requests = List.of(input("first-held", true), input("second-held", true));
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2)) {
            pending.open();
            assertThat(admitGroup(pending, requests)).allSatisfy(outcome -> assertThat(outcome.failure()).isNull());
            assertThat(count("message_source")).isEqualTo(2);
            assertThat(count("message_execution")).isZero();
            assertThat(count("message_execution_source")).isZero();
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var selected = new PostgresqlSelectedRouterStore(pending, 2)) {
            pending.open();
            selected.open();
            assertThat(selected.selectToRouter(2)).isZero();
            assertThat(admitGroup(pending, requests)).allSatisfy(outcome -> assertThat(outcome.failure()).isNull());
            pending.complete(Set.of(requests.getFirst().source()));
            var ordinary = input("ordinary", false);
            assertThat(admitGroup(pending, List.of(ordinary)).getFirst().failure()).isNull();
            assertThat(selected.selectToRouter(2)).isOne();
            assertThat(selected.take(Duration.ZERO).orElseThrow().sources()).containsExactly(ordinary.source());
            assertThat(count("message_source")).isEqualTo(2);
        }
    }

    private static Input input(String body, boolean held) {
        var source = source();
        return new Input(source, message(source, body), held);
    }

    /** Behavioral assertions are shared with the pre-change single-admission adapter. */
    private static List<Result> admitGroup(PostgresqlPendingMessageStore pending, List<Input> requests) {
        return PostgresqlAdmissionBatch.admit(pending, requests.stream().map(request ->
                new PostgresqlAdmissionBatch.Request(request.source(), request.message(), request.held())).toList())
                .stream().map(outcome -> new Result(outcome.source(), outcome.failure())).toList();
    }

    private record Input(SourceId source, StandardMessage message, boolean held) { }

    private record Result(SourceId source, OutboundStorageException failure) { }
}
