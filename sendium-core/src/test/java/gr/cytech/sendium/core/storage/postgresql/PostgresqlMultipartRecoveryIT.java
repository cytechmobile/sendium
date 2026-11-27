package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.accept;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.part;
import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlMultipartRecoveryIT extends PostgresqlStorageITSupport {
    @Test
    void missingDuplicateExecutionOwnerFailsClosedWithoutDeletingSources() throws Exception {
        SourceId duplicate;
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3)) {
            pending.open();
            var first = accept(pending, part(2, 1, "A"));
            duplicate = accept(pending, part(2, 1, "duplicate")).source();
            var second = accept(pending, part(2, 2, "B"));
            pending.makeMultipartReady(Set.of(first.source(), second.source()));
        }
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(
                "DELETE FROM sendium.message_execution_source WHERE source_id = ?")) {
            statement.setObject(1, duplicate.value());
            assertThat(statement.executeUpdate()).isOne();
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3)) {
            assertReason(pending::open, UNAVAILABLE);
            assertThat(count("message_source")).isEqualTo(3);
            assertThat(count("multipart_member")).isEqualTo(3);
        }
    }

    @Test
    void inconsistentRelationalDeadlineFailsClosedWithoutDeletingSources() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3)) {
            pending.open();
            accept(pending, part(3, 1, "A"));
        }
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            assertThat(statement.executeUpdate("UPDATE sendium.multipart_group SET deadline_nanos = (deadline_nanos + 1) % 1000000000"))
                    .isOne();
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3)) {
            assertReason(pending::open, UNAVAILABLE);
            assertThat(count("message_source")).isOne();
        }
    }

    @Test
    void multipartCleanupReconcilesRollbackAndUnknownCommit() throws Exception {
        for (var failure : new FaultDataSource.Failure[]{FaultDataSource.Failure.BEFORE_COMMIT, FaultDataSource.Failure.AFTER_COMMIT}) {
            var faults = configure(new FaultDataSource());
            Set<SourceId> sources;
            try (var pending = new PostgresqlPendingMessageStore(faults, 3)) {
                pending.open();
                var first = accept(pending, part(2, 1, "A"));
                var duplicate = accept(pending, part(2, 1, "duplicate"));
                var second = accept(pending, part(2, 2, "B"));
                sources = Set.of(first.source(), duplicate.source(), second.source());
                pending.makeMultipartReady(Set.of(first.source(), second.source()));
                faults.next.set(failure);
                assertReason(() -> pending.complete(sources), UNAVAILABLE);
                int retained = failure == FaultDataSource.Failure.BEFORE_COMMIT ? 3 : 0;
                assertThat(count("message_source")).isEqualTo(retained);
                assertThat(count("multipart_member")).isEqualTo(retained);
                assertThat(count("multipart_group")).isEqualTo(retained == 0 ? 0 : 1);
            }
            try (var pending = new PostgresqlPendingMessageStore(dataSource, 3)) {
                pending.open();
                if (failure == FaultDataSource.Failure.BEFORE_COMMIT) {
                    assertThat(pending.stageNext(Instant.now(), selected -> {
                        assertThat(selected.sources()).isEqualTo(sources);
                        assertThat(selected.message().body).isEqualTo("AB");
                    })).isTrue();
                }
                pending.complete(sources);
                pending.complete(sources);
                assertThat(count("message_execution")).isZero();
                assertThat(count("multipart_group")).isZero();
            }
        }
    }
}
