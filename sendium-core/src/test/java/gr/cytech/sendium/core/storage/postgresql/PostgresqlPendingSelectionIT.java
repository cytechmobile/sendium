package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.storage.memory.MemorySelectedRouterStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.accept;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.part;
import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlPendingSelectionIT extends PostgresqlStorageITSupport {
    private static final Instant NOW = Instant.parse("2026-11-27T12:00:00Z");

    @Test
    void ordinaryTrafficBypassesWaitingGroups() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1001)) {
            pending.open();
            for (int index = 0; index < 1000; index++) {
                var message = part(3, 1, "waiting");
                message.owner_id = "account-" + index;
                accept(pending, message);
            }
            var ordinary = source();
            pending.admit(ordinary, message(ordinary, "ordinary"));
            // Any attempt to hydrate a waiting part in selection would now fail.
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
                assertThat(statement.executeUpdate("UPDATE sendium.message_source SET payload = '\\x00' WHERE initially_held"))
                        .isEqualTo(1000);
            }
            assertThat(pending.stageNext(Instant.now(), selected -> {
                assertThat(selected.sources()).containsExactly(ordinary);
                assertThat(selected.message().body).isEqualTo("ordinary");
            })).isTrue();
            assertThat(pending.stageNext(Instant.now(), ignored -> { })).isFalse();
        }
    }

    @Test
    void boundedEligiblePriorityBatch() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 5, message -> Instant.parse(message.timestamp));
             var selected = new MemorySelectedRouterStore<>(pending, 2, Clock.fixed(NOW, ZoneOffset.UTC))) {
            pending.open();
            selected.open();
            var high = source();
            var medium = source();
            var low = source();
            var future = source();
            var held = source();
            for (var entry : java.util.Map.of(high, 3, medium, 2, low, 1).entrySet()) {
                var message = message(entry.getKey(), "eligible");
                message.priority = entry.getValue();
                message.timestamp = NOW.minusSeconds(1).toString();
                pending.admit(entry.getKey(), message);
            }
            var later = message(future, "future");
            later.priority = 3;
            later.timestamp = NOW.plusSeconds(60).toString();
            pending.admit(future, later);
            pending.admitHeld(held, message(held, "held eligibility must not be evaluated"));
            assertThat(selected.selectToRouter(2)).isEqualTo(2);
            var first = selected.take(Duration.ZERO).orElseThrow();
            var second = selected.take(Duration.ZERO).orElseThrow();
            assertThat(first.sources()).containsExactly(high);
            assertThat(second.sources()).containsExactly(medium);
            assertThat(selected.selectToRouter(1)).isZero();
            selected.markRouted(first.id());
            pending.complete(Set.of(high));
            selected.complete(first.id());
            assertThat(selected.selectToRouter(1)).isOne();
            assertThat(selected.take(Duration.ZERO).orElseThrow().sources()).containsExactly(low);
            assertThat(pending.find(future)).isPresent();
            assertThat(pending.find(held)).isPresent();
        }
    }

    @Test
    void unselectedPayloadIsNotHydrated() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var selected = new MemorySelectedRouterStore<>(pending, 1)) {
            pending.open();
            selected.open();
            var high = source();
            var highMessage = message(high, "selected");
            highMessage.priority = 3;
            pending.admit(high, highMessage);
            var low = source();
            var lowMessage = message(low, "not selected");
            lowMessage.priority = 1;
            pending.admit(low, lowMessage);
            try (var connection = dataSource.getConnection();
                 var statement = connection.prepareStatement("UPDATE sendium.message_source SET payload = ? WHERE source_id = ?")) {
                statement.setBytes(1, new byte[]{0});
                statement.setObject(2, low.value());
                statement.executeUpdate();
            }
            assertThat(selected.selectToRouter(1)).isOne();
            assertThat(selected.take(Duration.ZERO).orElseThrow().sources()).containsExactly(high);
        }
    }

    @Test
    void volatileClaimsAreClearedOnlyWhenANewOwnerRecovers() throws Exception {
        var source = source();
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1);
             var selected = new MemorySelectedRouterStore<>(pending, 1)) {
            pending.open();
            selected.open();
            pending.admit(source, message(source, "accepted"));
            assertThat(selected.selectToRouter(1)).isOne();
            var taken = selected.take(Duration.ZERO).orElseThrow();
            taken.message().body = "volatile mutation";
            pending.open();
            assertThat(pending.stageNext(NOW, ignored -> { })).isFalse();
        }
        try (var recovered = new PostgresqlPendingMessageStore(dataSource, 1);
             var selected = new MemorySelectedRouterStore<>(recovered, 1)) {
            recovered.open();
            selected.open();
            assertThat(selected.selectToRouter(1)).isOne();
            assertThat(selected.take(Duration.ZERO).orElseThrow().message().body).isEqualTo("accepted");
        }
    }

    @Test
    void failedMemoryPublicationMakesOldQueuesUnavailable() {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1)) {
            pending.open();
            var source = source();
            pending.admit(source, message(source, "accepted"));
            assertReason(() -> pending.stageNext(NOW, ignored -> {
                throw new IllegalStateException("injected partial publication");
            }), UNAVAILABLE);
            assertReason(() -> pending.find(source), UNAVAILABLE);
        }
        try (var recovered = new PostgresqlPendingMessageStore(dataSource, 1)) {
            recovered.open();
            assertThat(recovered.stageNext(NOW, ignored -> { })).isTrue();
        }
    }
}
