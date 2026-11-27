package gr.cytech.sendium.core.storage.postgresql;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.accept;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.part;
import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlMultipartSelectionIT extends PostgresqlStorageITSupport {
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
}
