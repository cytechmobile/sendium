package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.outbound.OutboundWork.Assignment;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlExecutionStatusIT extends PostgresqlStorageITSupport {
    @Test
    void persistsDescriptiveLifecycleStatusesThroughStagedCleanup() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1);
             var selected = new PostgresqlSelectedRouterStore(pending, 1);
             var routed = new PostgresqlRoutedWorkStore(pending, 1)) {
            pending.open();
            selected.open();
            routed.open();
            var source = source();
            pending.admit(source, message(source, "lifecycle"));
            assertStatus("ACCEPTED");

            assertThat(selected.selectToRouter(1)).isOne();
            var selection = selected.take(Duration.ZERO).orElseThrow();
            assertStatus("SELECTED");

            var work = routed.record(new Assignment<>(selection.id(), selection.sources(),
                    new Destination<>("provider", selection.message())));
            selected.markRouted(selection.id());
            assertStatus("DESTINATION_ASSIGNED");

            assertThat(routed.take("provider", Duration.ZERO)).isPresent();
            routed.complete(work.id());
            assertStatus("OUTBOUND_COMPLETE");
            assertThat(count("message_source")).isOne();

            pending.complete(Set.of(source));
            assertStatus("SOURCES_REMOVED");
            assertThat(count("message_source")).isZero();

            selected.complete(selection.id());
            routed.forget(selection.id());
            assertThat(count("message_execution")).isZero();
        }
    }

    private static void assertStatus(String expected) throws Exception {
        try (var connection = dataSource.getConnection();
             var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT status FROM sendium.message_execution")) {
            assertThat(row.next()).isTrue();
            assertThat(row.getString(1)).isEqualTo(expected);
            assertThat(row.next()).isFalse();
        }
    }
}
