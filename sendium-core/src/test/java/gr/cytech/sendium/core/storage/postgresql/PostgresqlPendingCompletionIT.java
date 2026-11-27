package gr.cytech.sendium.core.storage.postgresql;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlPendingCompletionIT extends PostgresqlStorageITSupport {
    @Test
    void reconcilesUnknownCommit() throws Exception {
        var faults = configure(new FaultDataSource());
        var first = source();
        var second = source();
        var unrelated = source();
        try (var pending = new PostgresqlPendingMessageStore(faults, 3)) {
            pending.open();
            pending.admit(first, message(first, "first"));
            pending.admitHeld(second, message(second, "held"));
            pending.admit(unrelated, message(unrelated, "unrelated"));
            faults.next.set(FaultDataSource.Failure.AFTER_COMMIT);
            assertReason(() -> pending.complete(Set.of(first, second)), UNAVAILABLE);
            assertReason(() -> pending.find(unrelated), UNAVAILABLE);
            assertThat(count("message_source")).isOne();
            assertThat(count("message_execution")).isOne();
        }
        try (var recovered = new PostgresqlPendingMessageStore(dataSource, 3)) {
            recovered.open();
            recovered.complete(Set.of(first, second));
            recovered.complete(Set.of(source()));
            assertThat(recovered.find(unrelated).orElseThrow().body).isEqualTo("unrelated");
            assertThat(count("message_execution_source")).isOne();
        }
    }

    @Test
    void rollbackDoesNotFreeCapacityOrRemoveOwnership() throws Exception {
        var faults = configure(new FaultDataSource());
        var source = source();
        try (var pending = new PostgresqlPendingMessageStore(faults, 1)) {
            pending.open();
            pending.admit(source, message(source, "retained"));
            faults.next.set(FaultDataSource.Failure.BEFORE_COMMIT);
            assertReason(() -> pending.complete(Set.of(source)), UNAVAILABLE);
            assertThat(count("message_source")).isOne();
            assertThat(count("message_execution_source")).isOne();
        }
        try (var recovered = new PostgresqlPendingMessageStore(dataSource, 1)) {
            recovered.open();
            assertThat(recovered.find(source)).isPresent();
            recovered.complete(Set.of(source));
            recovered.complete(Set.of(source));
            var next = source();
            recovered.admit(next, message(next, "reused"));
        }
    }

    @Test
    void absentCompletionStillRequiresReadyStorage() {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1)) {
            var absent = Set.of(source());
            assertReason(() -> pending.complete(absent), UNAVAILABLE);
            pending.open();
            pending.complete(absent);
            pending.close();
            assertReason(() -> pending.complete(absent), UNAVAILABLE);
        }
    }
}
