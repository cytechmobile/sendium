package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.StandardMessage;
import org.junit.jupiter.api.Test;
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
        worker.offer(sms);

        assertThat(FileQueue.accepted(directory).poll().binheader).isEqualTo(sms.binheader);
        assertThat(FileQueue.accepted(directory).poll()).isNull();
        assertThat(FileQueue.worker(directory, "carrier_a", false).poll().serial).isEqualTo(sms.serial);
        assertThat(FileQueue.worker(directory, "carrier_a", false).poll()).isNull();
    }

    @Test
    void drainsFileQueueInPriorityOrder() {
        var worker = FileQueue.worker(directory, "carrier_a", true);
        var low = new StandardMessage();
        low.serial = "low";
        var high = new StandardMessage();
        high.serial = "high";
        high.priority = 9;
        worker.offer(low);
        worker.offer(high);

        var batch = new ArrayList<StandardMessage>();
        assertThat(worker.drainTo(batch, 2)).isEqualTo(2);
        assertThat(batch).extracting(item -> item.serial).containsExactly("high", "low");
        assertThat(worker.poll()).isNull();
    }
}
