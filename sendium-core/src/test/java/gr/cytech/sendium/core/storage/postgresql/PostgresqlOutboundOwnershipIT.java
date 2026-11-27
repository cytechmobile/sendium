package gr.cytech.sendium.core.storage.postgresql;

import org.junit.jupiter.api.Test;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.OWNERSHIP_CONFLICT;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlOutboundOwnershipIT extends PostgresqlStorageITSupport {
    @Test
    void rejectsConcurrentOwner() {
        try (var first = new PostgresqlPendingMessageStore(dataSource, 1);
             var second = new PostgresqlPendingMessageStore(dataSource, 1)) {
            first.open();
            assertReason(second::open, OWNERSHIP_CONFLICT);
            var source = source();
            first.admit(source, message(source, "first owner still works"));
        }
        try (var next = new PostgresqlPendingMessageStore(dataSource, 1)) {
            next.open();
            assertThat(next.sourcesAfter(null, 1)).hasSize(1);
        }
    }

    @Test
    void lostSessionRejectsStaleTransitions() throws Exception {
        var faults = configure(new FaultDataSource());
        try (var old = new PostgresqlPendingMessageStore(faults, 2)) {
            old.open();
            var accepted = source();
            old.admit(accepted, message(accepted, "accepted"));
            int pid;
            try (var statement = faults.session.get().createStatement(); var row = statement.executeQuery("SELECT pg_backend_pid()")) {
                assertThat(row.next()).isTrue();
                pid = row.getInt(1);
            }
            try (var connection = dataSource.getConnection();
                 var statement = connection.prepareStatement("SELECT pg_terminate_backend(?)")) {
                statement.setInt(1, pid);
                try (var row = statement.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getBoolean(1)).isTrue();
                }
            }
            var rejected = source();
            assertReason(() -> old.admit(rejected, message(rejected, "stale owner")), UNAVAILABLE);
            try (var replacement = new PostgresqlPendingMessageStore(dataSource, 2)) {
                replacement.open();
                assertThat(replacement.find(accepted)).isPresent();
                assertThat(replacement.find(rejected)).isEmpty();
                assertReason(() -> old.complete(java.util.Set.of(accepted)), UNAVAILABLE);
                assertThat(replacement.find(accepted)).isPresent();
                assertThat(faults.borrows.get()).isOne();
            }
        }
    }
}
