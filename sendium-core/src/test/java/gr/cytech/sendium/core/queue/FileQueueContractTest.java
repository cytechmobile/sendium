package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.StandardMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class FileQueueContractTest {
    @TempDir Path directory;

    @Test
    void queuedItemSurvivesRestartButPolledItemDoesNot() {
        var accepted = FileQueue.accepted(directory);
        var worker = FileQueue.worker(directory, "carrier_a", false);
        var sms = new StandardMessage();
        sms.serial = "source";
        sms.binheader = "0500037F0201";
        accepted.offer(sms);
        var outbound = new StandardMessage();
        outbound.serial = "outbound";
        worker.offer(outbound);

        var recovered = FileQueue.accepted(directory).poll();
        assertThat(recovered.serial).isEqualTo(sms.serial);
        assertThat(recovered.binheader).isEqualTo(sms.binheader);
        assertThat(FileQueue.accepted(directory).poll()).isNull();
        assertThat(FileQueue.worker(directory, "carrier_a", false).poll().serial).isEqualTo(outbound.serial);
        assertThat(FileQueue.worker(directory, "carrier_a", false).poll()).isNull();
    }

    @Test
    @Timeout(3)
    void timedEnqueueDoesNotInsertWhileAnotherConnectionHoldsTheWriteLock() throws Exception {
        var queue = FileQueue.accepted(directory);
        var sms = new StandardMessage();
        sms.serial = "blocked";

        try (var connection = queue.storage.dataSource.getConnection()) {
            connection.setAutoCommit(false);
            assertThat(queue.enqueue(sms, 50)).isFalse();
            connection.rollback();
        }

        assertThat(queue.poll()).isNull();
        assertThat(queue.enqueue(sms, 100)).isTrue();
        assertThat(queue.poll().serial).isEqualTo(sms.serial);
    }

    @Test
    void drainsFileQueueInPriorityOrder() {
        var worker = FileQueue.worker(directory, "carrier_a", true);
        var low = new StandardMessage();
        low.serial = "low";
        low.priority = 1;
        var medium = new StandardMessage();
        medium.serial = "medium";
        medium.priority = 5;
        var high = new StandardMessage();
        high.serial = "high";
        high.priority = 9;
        worker.offer(low);
        worker.offer(high);
        worker.offer(medium);

        var batch = new ArrayList<StandardMessage>();
        assertThat(worker.drainTo(batch, 2)).isEqualTo(2);
        assertThat(batch).extracting(item -> item.serial).containsExactly("high", "medium");
        assertThat(worker.poll().serial).isEqualTo("low");
        assertThat(worker.poll()).isNull();
    }

    @Test
    void transferBetweenTwoHandlesToTheSameFileLeavesTheQueueUnchanged() {
        Queue<StandardMessage> source = FileQueue.accepted(directory);
        Queue<StandardMessage> sameStore = FileQueue.accepted(directory);
        var first = new StandardMessage();
        first.serial = "first";
        var second = new StandardMessage();
        second.serial = "second";
        source.offer(first);
        source.offer(second);

        assertThat(source.drainTo(sameStore, 1)).isZero();
        assertThat(sameStore.poll().serial).isEqualTo("first");
        assertThat(sameStore.poll().serial).isEqualTo("second");
    }

    @Test
    void legacyUnboundedCollectionDrainLeavesPersistentItemsInPlace() {
        Queue<StandardMessage> queue = FileQueue.accepted(directory);
        var message = new StandardMessage();
        message.serial = "source";
        queue.offer(message);

        assertThat(queue.drainTo(new ArrayList<StandardMessage>())).isZero();
        assertThat(queue.poll().serial).isEqualTo("source");
    }
}
