package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.outbound.OutboundWork.Assignment;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.WorkId;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.ArrayList;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlBulkRoutedIT extends PostgresqlStorageITSupport {
    @ParameterizedTest
    @EnumSource(value = FaultDataSource.Failure.class, names = {"BEFORE_COMMIT", "AFTER_COMMIT"})
    void rollbackRetainsAssignments(FaultDataSource.Failure failure) throws Exception {
        var faults = configure(new FaultDataSource());
        var expected = new ArrayList<WorkId>();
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
            var recovered = new ArrayList<WorkId>();
            for (int index = 0; index < 3; index++) {
                var item = routed.take("provider", Duration.ZERO).orElseThrow();
                recovered.add(item.id());
                assertThat(item.message().body).isEqualTo("retained-" + index);
                var completed = routed.complete(item.id());
                pending.complete(completed.sources());
                routed.forget(completed.selection());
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
            routed.forget(completed.selection());
            assertThat(routed.take("a", Duration.ZERO).orElseThrow().id()).isEqualTo(later);
        }
    }

    private static WorkId record(PostgresqlPendingMessageStore pending, PostgresqlRoutedWorkStore routed,
                                 String destination, String body) {
        var assignment = PostgresqlRoutedRecoveryIT.admit(pending, body);
        return routed.record(new Assignment<>(assignment.selection(), assignment.sources(),
                new Destination<>(destination, assignment.destination().message()))).id();
    }
}
