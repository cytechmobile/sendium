package gr.cytech.sendium.core.dlr;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static gr.cytech.sendium.core.dlr.FileDlrTestSupport.httpState;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileDlrPublicationTest {
    @TempDir
    Path root;

    @Test
    void prePublicationFailureRestoresCommittedView() {
        MessageState committed = httpState();
        MessageState failed = httpState();
        try (var storage = FileDlrStorage.open(root)) {
            storage.recordProviderAccepted(committed, "P", "X");
            storage.beforeCommit = c -> {
                try (Statement statement = c.createStatement()) {
                    statement.executeUpdate("UPDATE dlr_message SET dlr_mask = 9");
                }
            };
            assertThatThrownBy(() -> storage.recordProviderAccepted(failed, "P", "X"))
                    .isInstanceOf(DlrStorageException.class)
                    .hasMessageContaining("reason:constraint");
            storage.beforeCommit = c -> { };

            assertThat(storage.correlationOwner("P", "X")).contains(committed.getGatewayMsgId());
            assertThat(storage.getState(failed.getGatewayMsgId())).isEmpty();
            assertThat(storage.getState(committed.getGatewayMsgId()).orElseThrow().getProviderMessageId()).isEqualTo("X");
            MessageState next = httpState();
            storage.recordProviderAccepted(next, "P", "Z");
            assertThat(storage.correlationOwner("P", "Z")).contains(next.getGatewayMsgId());
        }
    }

    @Test
    void uncertainCommitLatchesUnavailable() {
        MessageState lost = httpState();
        try (var storage = FileDlrStorage.open(root)) {
            storage.beforeCommit = c -> c.close();
            assertThatThrownBy(() -> storage.recordProviderAccepted(lost, "P", "X"))
                    .isInstanceOf(DlrStorageException.class);
            assertUnavailable(storage);
        }
        try (var reopened = FileDlrStorage.open(root)) {
            assertThat(reopened.getState(lost.getGatewayMsgId())).isEmpty();
            MessageState full = httpState();
            reopened.beforeCommit = c -> {
                try (Statement statement = c.createStatement()) {
                    statement.execute("PRAGMA max_page_count = " + FileDlrTestSupport.single(c, "PRAGMA page_count"));
                    statement.executeUpdate("INSERT INTO dlr_meta VALUES ('fill', printf('%.*c', 2000000, 'x'))");
                }
            };
            assertThatThrownBy(() -> reopened.recordProviderAccepted(full, "P", "F"))
                    .isInstanceOf(DlrStorageException.class)
                    .hasMessageContaining("sqliteCode13");
            assertUnavailable(reopened);
        }
        try (var reopened = FileDlrStorage.open(root)) {
            assertThat(reopened.correlationOwner("P", "F")).isEmpty();
        }
    }

    @Test
    @Timeout(10)
    void readersWaitForCompletePublication() throws Exception {
        MessageState accepted = httpState();
        try (var storage = FileDlrStorage.open(root)) {
            var result = duringPublication(storage, accepted, () -> storage.getState(accepted.getGatewayMsgId()));
            assertThat(result).get()
                    .satisfies(state -> assertThat(state.getProviderMessageId()).isEqualTo("X"));
        }
    }

    @Test
    @Timeout(10)
    void closeWaitsForPublicationBoundary() throws Exception {
        MessageState accepted = httpState();
        try (var storage = FileDlrStorage.open(root)) {
            duringPublication(storage, accepted, () -> {
                storage.close();
                return null;
            });
        }
        try (var reopened = FileDlrStorage.open(root)) {
            assertThat(reopened.correlationOwner("P", "X")).contains(accepted.getGatewayMsgId());
        }
    }

    private static <T> T duringPublication(FileDlrStorage storage, MessageState accepted, Callable<T> operation)
            throws Exception {
        var entered = new CompletableFuture<Thread>();
        var release = new CountDownLatch(1);
        storage.beforeCommit = c -> {
            entered.complete(Thread.currentThread());
            await(release);
        };
        try (var executor = Executors.newFixedThreadPool(2)) {
            var writer = executor.submit(() -> storage.recordProviderAccepted(accepted, "P", "X"));
            Future<T> result;
            try {
                var owner = entered.get(5, TimeUnit.SECONDS);
                var started = new CompletableFuture<Thread>();
                result = executor.submit(() -> {
                    started.complete(Thread.currentThread());
                    return operation.call();
                });
                assertBlockedByWriter(started.get(2, TimeUnit.SECONDS), owner, storage, result);
            } finally {
                release.countDown();
            }
            writer.get(5, TimeUnit.SECONDS);
            return result.get(5, TimeUnit.SECONDS);
        }
    }

    private static void assertBlockedByWriter(Thread contender, Thread writer, FileDlrStorage storage, Future<?> result)
            throws InterruptedException {
        var threads = ManagementFactory.getThreadMXBean();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!result.isDone() && System.nanoTime() < deadline) {
            var info = threads.getThreadInfo(contender.threadId());
            if (info != null && info.getThreadState() == Thread.State.BLOCKED
                    && info.getLockOwnerId() == writer.threadId()
                    && info.getLockInfo().getClassName().equals(FileDlrStorage.class.getName())
                    && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(storage)) {
                return;
            }
            Thread.sleep(1);
        }
        throw new AssertionError("Operation did not block on the file storage monitor held by the writer");
    }

    private static void assertUnavailable(FileDlrStorage storage) {
        assertThatThrownBy(() -> storage.getState(httpState().getGatewayMsgId()))
                .hasMessage("fileDlrStorage|error|reason:unavailable");
        assertThatThrownBy(() -> storage.recordProviderAccepted(httpState(), "P", "later"))
                .hasMessage("fileDlrStorage|error|reason:unavailable");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
