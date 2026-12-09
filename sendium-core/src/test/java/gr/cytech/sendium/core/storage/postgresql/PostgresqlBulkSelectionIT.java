package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlBulkSelectionIT extends PostgresqlStorageITSupport {
    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    @Test
    void preservesPriorityAndEligibility() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 8, message -> Instant.parse(message.timestamp));
             var selected = new PostgresqlSelectedRouterStore(pending, 3, Clock.fixed(NOW, ZoneOffset.UTC))) {
            pending.open();
            selected.open();
            var low = admit(pending, 1, NOW.minusSeconds(30));
            var tieFirst = admit(pending, 3, NOW.minusSeconds(10));
            var normal = admit(pending, 2, NOW.minusSeconds(30));
            var highEarlier = admit(pending, 3, NOW.minusSeconds(20));
            var tieSecond = admit(pending, 3, NOW.minusSeconds(10));
            var future = admit(pending, 3, NOW.plusSeconds(60));
            var held = source();
            pending.admitHeld(held, message(held, "held-without-eligibility"));
            assertThat(selected.selectToRouter(100)).isEqualTo(3);
            var first = selected.take(Duration.ZERO).orElseThrow();
            assertThat(first.sources()).containsExactly(highEarlier);
            assertThat(selected.take(Duration.ZERO).orElseThrow().sources()).containsExactly(tieFirst);
            assertThat(selected.take(Duration.ZERO).orElseThrow().sources()).containsExactly(tieSecond);
            assertThat(selected.selectToRouter(1)).isZero();
            selected.markRouted(first.id());
            pending.complete(first.sources());
            selected.complete(first.id());
            assertThat(selected.selectToRouter(1)).isOne();
            assertThat(selected.take(Duration.ZERO).orElseThrow().sources()).containsExactly(normal);
            for (var retained : List.of(low, future, held)) {
                assertThat(pending.find(retained)).isPresent();
            }
        }
    }

    @Test
    void rollbackPublishesNoRuntimeSelections() throws Exception {
        var faults = configure(new FaultDataSource());
        var first = source();
        var second = source();
        try (var pending = new PostgresqlPendingMessageStore(faults, 2);
             var selected = new PostgresqlSelectedRouterStore(pending, 2)) {
            pending.open();
            selected.open();
            pending.admit(first, message(first, "first"));
            pending.admit(second, message(second, "second"));
            faults.nextSelected.set(FaultDataSource.Failure.BEFORE_COMMIT);
            assertReason(() -> selected.selectToRouter(2), UNAVAILABLE);
            assertThatThrownBy(() -> selected.take(Duration.ZERO)).isInstanceOfSatisfying(OutboundStorageException.class,
                    failure -> assertThat(failure.reason()).isEqualTo(UNAVAILABLE));
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement();
                 var row = statement.executeQuery("""
                         SELECT count(*) FROM sendium.message_execution
                         WHERE status = 'ACCEPTED' AND claim_owner IS NULL AND selected_snapshot IS NULL
                         """)) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(2);
            }
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var selected = new PostgresqlSelectedRouterStore(pending, 2)) {
            pending.open();
            selected.open();
            assertThat(selected.selectToRouter(2)).isEqualTo(2);
            var taken = Set.of(selected.take(Duration.ZERO).orElseThrow().sources().iterator().next(),
                    selected.take(Duration.ZERO).orElseThrow().sources().iterator().next());
            assertThat(taken).containsExactlyInAnyOrder(first, second);
        }
    }

    @Test
    void doesNotHydrateOutsideRequestedWindow() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var selected = new PostgresqlSelectedRouterStore(pending, 1)) {
            pending.open();
            selected.open();
            var high = source();
            var highMessage = message(high, "valid-selected");
            highMessage.priority = 3;
            pending.admit(high, highMessage);
            var low = source();
            var lowMessage = message(low, "unselected");
            lowMessage.priority = 1;
            pending.admit(low, lowMessage);
            try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(
                    "UPDATE sendium.message_source SET payload = ? WHERE source_id = ?")) {
                statement.setBytes(1, new byte[]{0});
                statement.setObject(2, low.value());
                assertThat(statement.executeUpdate()).isOne();
            }
            assertThat(selected.selectToRouter(1)).isOne();
            assertThat(selected.take(Duration.ZERO).orElseThrow().sources()).containsExactly(high);
        }
    }

    private static SourceId admit(PostgresqlPendingMessageStore pending, int priority, Instant eligible) {
        var source = source();
        var message = message(source, "eligible");
        message.priority = priority;
        message.timestamp = eligible.toString();
        return pending.admit(source, message);
    }
}
