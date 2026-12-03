package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.Selected;
import gr.cytech.sendium.core.storage.memory.MemorySelectedRouterStore;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Set;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNSUPPORTED;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.accept;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.part;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

class PostgresqlSelectedRecoveryIT extends PostgresqlStorageITSupport {
    @Test
    void restoresCommittedSelection() throws Exception {
        Selected<StandardMessage> committed;
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3);
             var selected = new PostgresqlSelectedRouterStore(pending, 1)) {
            pending.open();
            selected.open();
            var first = accept(pending, part(2, 1, "A"));
            var duplicate = accept(pending, part(2, 1, "ignored duplicate"));
            var second = accept(pending, part(2, 2, "B"));
            pending.makeMultipartReady(Set.of(first.source(), second.source()));
            assertThat(selected.selectToRouter(1)).isOne();
            committed = selected.take(Duration.ZERO).orElseThrow();
            assertThat(committed.sources()).containsExactlyInAnyOrder(first.source(), duplicate.source(), second.source());
            assertThat(committed.message().body).isEqualTo("AB");
            committed.message().body = "volatile retry";
            selected.release(committed);
            var retry = selected.take(Duration.ZERO).orElseThrow();
            assertThat(retry.message().body).isEqualTo("volatile retry");
            selected.markRouted(retry.id());
            assertThat(pending.find(first.source()).orElseThrow().body).isEqualTo("A");
        }
        try (var pending = spy(new PostgresqlPendingMessageStore(dataSource, 3));
             var selected = new PostgresqlSelectedRouterStore(pending, 1)) {
            doThrow(new AssertionError("committed selection must not be prepared again")).when(pending).prepareBatch(any(), any(), anyInt());
            pending.open();
            selected.open();
            assertThat(selected.selectToRouter(1)).isZero();
            var restored = selected.take(Duration.ZERO).orElseThrow();
            assertThat(restored.id()).isEqualTo(committed.id());
            assertThat(restored.sources()).isEqualTo(committed.sources());
            assertThat(restored.message().body).isEqualTo("AB");
            assertThat(restored.message().reassembledParts).hasSize(2);
        }
    }

    @Test
    void rolledBackBatchRemainsEligible() throws Exception {
        var faults = configure(new FaultDataSource());
        var first = source();
        var second = source();
        try (var pending = new PostgresqlPendingMessageStore(faults, 2);
             var selected = new PostgresqlSelectedRouterStore(pending, 2)) {
            pending.open();
            selected.open();
            pending.admit(first, message(first, "first"));
            pending.admit(second, message(second, "second"));
            // Both snapshots now share one prepared JDBC batch; fail its transaction before commit.
            faults.selectedWritesBeforeFailure.set(1);
            faults.nextSelected.set(FaultDataSource.Failure.BEFORE_COMMIT);
            assertReason(() -> selected.selectToRouter(2), UNAVAILABLE);
            assertThat(selectedCount()).isZero();
            assertThat(count("message_source")).isEqualTo(2);
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement();
                 var rows = statement.executeQuery("""
                         SELECT count(*) FROM sendium.message_execution
                          WHERE status = 'ACCEPTED' AND claim_owner IS NULL AND selected_snapshot IS NULL
                         """)) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(2);
            }
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var selected = new PostgresqlSelectedRouterStore(pending, 2)) {
            pending.open();
            selected.open();
            assertThat(selected.selectToRouter(2)).isEqualTo(2);
            assertThat(selected.take(Duration.ZERO).orElseThrow().sources()).containsExactly(first);
            assertThat(selected.take(Duration.ZERO).orElseThrow().sources()).containsExactly(second);
        }
    }

    @Test
    void uncertainCommitRestoresEntireBatchWithoutRepublishing() throws Exception {
        var faults = configure(new FaultDataSource());
        try (var pending = new PostgresqlPendingMessageStore(faults, 2);
             var selected = new PostgresqlSelectedRouterStore(pending, 2)) {
            pending.open();
            selected.open();
            var first = source();
            var second = source();
            pending.admit(first, message(first, "first"));
            pending.admit(second, message(second, "second"));
            faults.nextSelected.set(FaultDataSource.Failure.AFTER_COMMIT);
            assertReason(() -> selected.selectToRouter(2), UNAVAILABLE);
            assertThat(selectedCount()).isEqualTo(2);
            assertReason(() -> selected.selectToRouter(1), UNAVAILABLE);
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var selected = new PostgresqlSelectedRouterStore(pending, 2)) {
            pending.open();
            selected.open();
            assertThat(selected.selectToRouter(2)).isZero();
            assertThat(selected.take(Duration.ZERO)).isPresent();
            assertThat(selected.take(Duration.ZERO)).isPresent();
            assertThat(selected.take(Duration.ZERO)).isEmpty();
            assertThat(selectedCount()).isEqualTo(2);
        }
    }

    @Test
    void selectedRecordsRejectVolatileBackendDowngrade() {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1);
             var selected = new PostgresqlSelectedRouterStore(pending, 1)) {
            pending.open();
            selected.open();
            var source = source();
            pending.admit(source, message(source, "retained"));
            selected.selectToRouter(1);
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1);
             var memory = new MemorySelectedRouterStore<>(pending, 1)) {
            pending.open();
            assertReason(memory::open, UNSUPPORTED);
        }
    }

    @Test
    void fatalPreparationFailureRollsBackAndFencesTheOwner() throws Exception {
        try (var pending = spy(new PostgresqlPendingMessageStore(dataSource, 2));
             var selected = new PostgresqlSelectedRouterStore(pending, 2)) {
            pending.open();
            selected.open();
            var first = source();
            var second = source();
            pending.admit(first, message(first, "first"));
            pending.admit(second, message(second, "second"));
            doAnswer(invocation -> {
                invocation.callRealMethod();
                throw new AssertionError("injected fatal batch preparation failure");
            }).when(pending).prepareBatch(any(), any(), anyInt());
            assertThatThrownBy(() -> selected.selectToRouter(2)).isInstanceOf(AssertionError.class);
            // A later read must not commit a transaction left active by a fatal preparation error.
            assertReason(() -> pending.find(first), UNAVAILABLE);
            assertThat(selectedCount()).isZero();
            assertThat(count("message_source")).isEqualTo(2);
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2);
             var selected = new PostgresqlSelectedRouterStore(pending, 2)) {
            pending.open();
            selected.open();
            assertThat(selected.selectToRouter(2)).isEqualTo(2);
        }
    }

    private static int selectedCount() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT count(*) FROM sendium.message_execution WHERE status = 'SELECTED'")) {
            assertThat(row.next()).isTrue();
            return row.getInt(1);
        }
    }
}
