package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.Assignment;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.ExecutionId;
import gr.cytech.sendium.core.outbound.OutboundWork.Selected;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlBulkRoutedIT extends PostgresqlStorageITSupport {
    @ParameterizedTest
    @EnumSource(value = FaultDataSource.Failure.class, names = {"BEFORE_COMMIT", "AFTER_COMMIT"})
    void rollbackRetainsAssignments(FaultDataSource.Failure failure) throws Exception {
        var faults = configure(new FaultDataSource());
        var expected = new ArrayList<ExecutionId>();
        try (var pending = new PostgresqlPendingMessageStore(faults, 3);
             var routed = new PostgresqlRoutedWorkStore(pending, 3, 2)) {
            pending.open();
            routed.open();
            for (int index = 0; index < 3; index++) {
                expected.add(routed.record(PostgresqlRoutedRecoveryIT.admit(pending, "retained-" + index)).id());
            }
            faults.next.set(failure);
            assertThatThrownBy(() -> routed.take("provider", Duration.ZERO)).isInstanceOfSatisfying(
                    OutboundStorageException.class, storage -> assertThat(storage.reason()).isEqualTo(UNAVAILABLE));
            assertThat(count("message_source")).isEqualTo(3);
            assertThat(count("message_execution")).isEqualTo(3);
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3);
             var routed = new PostgresqlRoutedWorkStore(pending, 3, 2)) {
            pending.open();
            routed.open();
            var recovered = new ArrayList<ExecutionId>();
            for (int index = 0; index < 3; index++) {
                var item = routed.take("provider", Duration.ZERO).orElseThrow();
                recovered.add(item.id());
                assertThat(item.message().body).isEqualTo("retained-" + index);
                var completed = routed.complete(item.id());
                pending.complete(completed.sources());
                routed.forget(completed.id());
            }
            assertThat(recovered).containsExactlyElementsOf(expected);
            assertThat(routed.take("provider", Duration.ZERO)).isEmpty();
            assertThat(count("message_source")).isZero();
            assertThat(count("message_execution")).isZero();
        }
    }

    @Test
    void preservesDestinationOrderAndPrefetchLimit() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 5);
             var routed = new PostgresqlRoutedWorkStore(pending, 5, 2)) {
            pending.open();
            routed.open();
            var first = record(pending, routed, "a", "first");
            var other = record(pending, routed, "b", "other");
            var second = record(pending, routed, "a", "second");
            var later = record(pending, routed, "a", "later");
            assertThat(routed.take("a", Duration.ZERO).orElseThrow().id()).isEqualTo(first);
            assertThat(routed.take("a", Duration.ZERO).orElseThrow().id()).isEqualTo(second);
            assertThat(routed.take("a", Duration.ZERO)).isEmpty();
            assertThat(routed.take("b", Duration.ZERO).orElseThrow().id()).isEqualTo(other);
            var completed = routed.complete(first);
            pending.complete(completed.sources());
            routed.forget(completed.id());
            assertThat(routed.take("a", Duration.ZERO).orElseThrow().id()).isEqualTo(later);
        }
    }

    @Test
    void claimsHighestPriorityPerDestinationWithFifoTies() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 5);
             var routed = new PostgresqlRoutedWorkStore(pending, 5, 2)) {
            pending.open();
            routed.open();
            var low = record(pending, routed, "a", "low", 1);
            var highFirst = record(pending, routed, "a", "high-first", 3);
            var otherProvider = record(pending, routed, "b", "other", 3);
            var normal = record(pending, routed, "a", "normal", 2);
            var highSecond = record(pending, routed, "a", "high-second", 3);

            assertThat(takeAndComplete(pending, routed, "a")).isEqualTo(highFirst);
            assertThat(takeAndComplete(pending, routed, "a")).isEqualTo(highSecond);
            assertThat(takeAndComplete(pending, routed, "a")).isEqualTo(normal);
            assertThat(takeAndComplete(pending, routed, "a")).isEqualTo(low);
            assertThat(takeAndComplete(pending, routed, "b")).isEqualTo(otherProvider);
        }
    }

    @Test
    void nextClaimIncludesLateAssignmentWithAnOlderSequence() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3);
             var routed = new PostgresqlRoutedWorkStore(pending, 3, 1)) {
            pending.open();
            routed.open();
            var source = source();
            var message = message(source, "late assignment");
            message.priority = 3;
            pending.admit(source, message);
            var selection = new AtomicReference<Selected<StandardMessage>>();
            assertThat(pending.stageNext(Instant.now(), selection::set)).isTrue();
            var first = record(pending, routed, "a", "first claim", 2);
            var later = record(pending, routed, "a", "later in backlog", 2);
            assertThat(takeAndComplete(pending, routed, "a")).isEqualTo(first);

            var late = selection.get();
            routed.record(new Assignment<>(late.id(), late.sources(), new Destination<>("a", late.message())));
            assertThat(takeAndComplete(pending, routed, "a")).isEqualTo(late.id());
            assertThat(takeAndComplete(pending, routed, "a")).isEqualTo(later);
        }
    }

    private static ExecutionId record(PostgresqlPendingMessageStore pending, PostgresqlRoutedWorkStore routed,
                                 String destination, String body) {
        var assignment = PostgresqlRoutedRecoveryIT.admit(pending, body);
        return routed.record(new Assignment<>(assignment.id(), assignment.sources(),
                new Destination<>(destination, assignment.destination().message()))).id();
    }

    private static ExecutionId record(PostgresqlPendingMessageStore pending, PostgresqlRoutedWorkStore routed,
                                      String destination, String body, int priority) {
        var source = source();
        var message = message(source, body);
        message.priority = priority;
        pending.admit(source, message);
        return routed.record(new Assignment<>(new ExecutionId(UUID.randomUUID()), Set.of(source), new Destination<>(destination, message))).id();
    }

    private static ExecutionId takeAndComplete(PostgresqlPendingMessageStore pending, PostgresqlRoutedWorkStore routed, String destination)
            throws InterruptedException {
        var taken = routed.take(destination, Duration.ZERO).orElseThrow();
        var completed = routed.complete(taken.id());
        pending.complete(completed.sources());
        routed.forget(completed.id());
        return taken.id();
    }
}
