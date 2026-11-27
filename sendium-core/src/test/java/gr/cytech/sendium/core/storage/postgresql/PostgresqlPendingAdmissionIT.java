package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.CAPACITY_EXCEEDED;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNSUPPORTED;
import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlPendingAdmissionIT extends PostgresqlStorageITSupport {
    @Test
    void sameSourceRetryKeepsOriginal() throws Exception {
        var id = source();
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1)) {
            pending.open();
            var original = message(id, "first");
            assertThat(pending.admit(id, original)).isEqualTo(id);
            original.body = "caller mutation";
            var retry = message(id, "replacement");
            retry.field1 = new Object();
            assertThat(pending.admitHeld(id, retry)).isEqualTo(id);
            var recovered = pending.find(id).orElseThrow();
            assertThat(recovered.body).isEqualTo("first");
            recovered.body = "lookup mutation";
            assertThat(pending.find(id).orElseThrow().body).isEqualTo("first");
            assertThat(count("message_source")).isOne();
        }
        try (var recovered = new PostgresqlPendingMessageStore(dataSource, 1)) {
            recovered.open();
            assertThat(recovered.find(id).orElseThrow().body).isEqualTo("first");
        }
    }

    @Test
    void commitFailureDoesNotReturnSuccess() throws Exception {
        var faults = configure(new FaultDataSource());
        var id = source();
        try (var pending = new PostgresqlPendingMessageStore(faults, 1)) {
            pending.open();
            faults.next.set(FaultDataSource.Failure.BEFORE_COMMIT);
            assertReason(() -> pending.admit(id, message(id, "uncommitted")), UNAVAILABLE);
            assertThat(pending.status().state()).isEqualTo(OutboundStage.State.FAILED);
            assertThat(count("message_source")).isZero();
            assertThat(count("message_execution")).isZero();
            assertThat(faults.borrows.get()).isOne();
        }
    }

    @Test
    void rollbackFailureCannotCommitDuringSessionRelease() throws Exception {
        var faults = configure(new FaultDataSource());
        var id = source();
        try (var pending = new PostgresqlPendingMessageStore(faults, 1)) {
            pending.open();
            faults.next.set(FaultDataSource.Failure.BEFORE_COMMIT);
            faults.failRollback.set(true);
            assertReason(() -> pending.admit(id, message(id, "must not commit on close")), UNAVAILABLE);
            assertThat(count("message_source")).isZero();
            assertThat(count("message_execution")).isZero();
        }
    }

    @Test
    void corruptAcceptedEnvelopeFailsRecoveryWithoutDeletingIt() throws Exception {
        var id = source();
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1)) {
            pending.open();
            pending.admit(id, message(id, "retained"));
        }
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement("UPDATE sendium.message_source SET payload = ? WHERE source_id = ?")) {
            statement.setBytes(1, new byte[]{0});
            statement.setObject(2, id.value());
            statement.executeUpdate();
        }
        try (var recovered = new PostgresqlPendingMessageStore(dataSource, 1)) {
            assertReason(recovered::open, UNAVAILABLE);
            assertThat(recovered.status().state()).isEqualTo(OutboundStage.State.FAILED);
            assertThat(count("message_source")).isOne();
        }
    }

    @Test
    void unknownAdmissionCommitCanBeRecoveredByStableSourceId() throws Exception {
        var faults = configure(new FaultDataSource());
        var id = source();
        try (var pending = new PostgresqlPendingMessageStore(faults, 1)) {
            pending.open();
            faults.next.set(FaultDataSource.Failure.AFTER_COMMIT);
            assertReason(() -> pending.admit(id, message(id, "committed")), UNAVAILABLE);
            assertThat(count("message_source")).isOne();
            assertReason(() -> pending.find(id), UNAVAILABLE);
        }
        try (var recovered = new PostgresqlPendingMessageStore(dataSource, 1)) {
            recovered.open();
            assertThat(recovered.admit(id, message(id, "replacement"))).isEqualTo(id);
            assertThat(recovered.find(id).orElseThrow().body).isEqualTo("committed");
            assertThat(count("message_execution")).isOne();
        }
    }

    @Test
    void invalidEnvelopeLeavesNoSource() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 1)) {
            pending.open();
            var id = source();
            var invalid = message(id, "invalid");
            invalid.field1 = new Object();
            assertReason(() -> pending.admit(id, invalid), UNSUPPORTED);
            assertThat(count("message_source")).isZero();
            assertThat(pending.status().state()).isEqualTo(OutboundStage.State.READY);
            var mismatch = message(source(), "wrong identity");
            assertReason(() -> pending.admit(id, mismatch), UNSUPPORTED);
            var wrongPriority = message(id, "invalid priority");
            wrongPriority.priority = 4;
            assertReason(() -> pending.admit(id, wrongPriority), UNSUPPORTED);
            assertThat(count("message_execution")).isZero();
        }
    }

    @Test
    void capacityIncludesHeldSourcesAndSerializesConcurrentAdmission() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            pending.open();
            var tasks = new ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int index = 0; index < 16; index++) {
                tasks.add(executor.submit(() -> {
                    var id = source();
                    try {
                        pending.admitHeld(id, message(id, "held"));
                        return true;
                    } catch (gr.cytech.sendium.core.storage.OutboundStorageException failure) {
                        assertThat(failure.reason()).isEqualTo(CAPACITY_EXCEEDED);
                        return false;
                    }
                }));
            }
            int accepted = 0;
            for (var task : tasks) {
                if (task.get(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    accepted++;
                }
            }
            assertThat(accepted).isEqualTo(4);
            assertThat(count("message_source")).isEqualTo(4);
            assertThat(count("message_execution")).isZero();
            var retained = pending.sourcesAfter(null, 1).getFirst();
            pending.complete(Set.of(retained));
            var next = source();
            pending.admit(next, message(next, "space reused"));
        }
    }

    @Test
    void recoveryCursorUsesJavaUuidOrderingAcrossBothSignBits() {
        var ids = List.of(new UUID(Long.MIN_VALUE, 0), new UUID(-1, 0),
                new UUID(0, Long.MIN_VALUE), new UUID(0, -1), new UUID(0, 0), new UUID(Long.MAX_VALUE, 0))
                .stream().map(SourceId::new).sorted(Comparator.comparing(SourceId::value)).toList();
        try (var pending = new PostgresqlPendingMessageStore(dataSource, ids.size())) {
            pending.open();
            ids.reversed().forEach(id -> pending.admitHeld(id, message(id, "cursor")));
            var first = pending.sourcesAfter(null, 2);
            assertThat(first).containsExactlyElementsOf(ids.subList(0, 2));
            pending.complete(Set.copyOf(first));
            assertThat(pending.sourcesAfter(first.getLast(), 10)).containsExactlyElementsOf(ids.subList(2, ids.size()));
        }
    }

    @Test
    void recoveryKeepsSourcesAboveReducedCapacity() {
        var a = source();
        var b = source();
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2)) {
            pending.open();
            pending.admit(a, message(a, "a"));
            pending.admitHeld(b, message(b, "b"));
        }
        try (var recovered = new PostgresqlPendingMessageStore(dataSource, 1)) {
            recovered.open();
            var other = source();
            assertReason(() -> recovered.admit(other, message(other, "overfull")), CAPACITY_EXCEEDED);
            assertThat(recovered.find(a)).isPresent();
            assertThat(recovered.find(b)).isPresent();
        }
    }
}
