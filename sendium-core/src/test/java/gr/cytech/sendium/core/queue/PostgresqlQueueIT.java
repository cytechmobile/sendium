package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.PostgresqlQueue.EnqueueBatchSettings;
import gr.cytech.sendium.core.worker.ClientDlr;
import gr.cytech.sendium.core.worker.ClientMo;
import gr.cytech.sendium.core.worker.ForwardMoService.ForwardFormat;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Key;
import gr.cytech.sendium.core.worker.RawProviderDlr;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class PostgresqlQueueIT {
    private static final PostgreSQLContainer POSTGRESQL = new PostgreSQLContainer("postgres:17-alpine");
    private static final PGSimpleDataSource DATA_SOURCE = new PGSimpleDataSource();

    @BeforeAll
    static void migrateSchema() {
        POSTGRESQL.start();
        DATA_SOURCE.setUrl(POSTGRESQL.getJdbcUrl());
        DATA_SOURCE.setUser(POSTGRESQL.getUsername());
        DATA_SOURCE.setPassword(POSTGRESQL.getPassword());
        Flyway.configure().dataSource(DATA_SOURCE).schemas("sendium_outbound")
                .locations("classpath:db/sendium-outbound/postgresql").load().migrate();
    }

    @AfterAll
    static void stopPostgresql() {
        POSTGRESQL.stop();
    }

    @Test
    void queuedItemSurvivesRestart() {
        var accepted = PostgresqlQueue.accepted(DATA_SOURCE);
        var worker = PostgresqlQueue.worker(DATA_SOURCE, "restart", false);
        var sms = message();
        sms.binheader = "0500037F0201";
        sms.field1 = 7;
        sms.field4 = "billing-info";
        var key = new Key("carrier", "provider-id");
        var raw = new RawProviderDlr(key, "origin", "destination", "receipt", 1, "000", null);
        var rejection = ClientDlr.providerRejection(sms, null, "001");
        var mo = new ClientMo("https://example.test/mo", ForwardFormat.values()[0]);
        mo.restoreForwardingAttempts(4);
        assertThat(accepted.enqueue(sms, 5_000)).isTrue();
        assertThat(accepted.offer(raw)).isTrue();
        assertThat(worker.offer(rejection)).isTrue();
        assertThat(worker.offer(mo)).isTrue();

        var reopenedAccepted = PostgresqlQueue.accepted(DATA_SOURCE);
        var reopenedWorker = PostgresqlQueue.worker(DATA_SOURCE, "restart", false);
        var restoredSms = reopenedAccepted.poll();
        assertThat(restoredSms.serial).isEqualTo(sms.serial);
        assertThat(restoredSms.binheader).isEqualTo(sms.binheader);
        assertThat(restoredSms.field1).isEqualTo(7);
        assertThat(restoredSms.field4).isEqualTo("billing-info");
        assertThat(((RawProviderDlr) reopenedAccepted.poll()).providerKey()).isEqualTo(key);
        var restoredDlr = (ClientDlr) reopenedWorker.poll();
        assertThat(restoredDlr.isProviderRejected()).isTrue();
        assertThat(restoredDlr.dlrReturnMetadata).isEqualTo(sms.dlrReturnMetadata);
        var restoredMo = (ClientMo) reopenedWorker.poll();
        assertThat(restoredMo.callbackUrl()).isEqualTo(mo.callbackUrl());
        assertThat(restoredMo.callbackFormat()).isEqualTo(mo.callbackFormat());
        assertThat(restoredMo.forwardingAttempts()).isEqualTo(4);
    }

    @Test
    @Timeout(10)
    void timedEnqueueCancelsInsertBlockedByATableLock() throws Exception {
        var queue = PostgresqlQueue.worker(DATA_SOURCE, "blocked_enqueue", false);
        var sms = message();

        try (var connection = DATA_SOURCE.getConnection(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("LOCK TABLE sendium_outbound.blocked_enqueue_queue IN ACCESS EXCLUSIVE MODE");
            assertThat(queue.enqueue(sms, 1_000)).isFalse();
            connection.rollback();
        }

        assertThat(queue.poll()).isNull();
        assertThat(queue.enqueue(sms, 1_000)).isTrue();
        assertThat(queue.poll().serial).isEqualTo(sms.serial);
    }

    @Test
    @Timeout(10)
    void dispatchEnqueuesFillAndCommitOneBatchInOrder() throws Exception {
        try (var queue = PostgresqlQueue.worker(DATA_SOURCE, "async_batch", false, () -> new EnqueueBatchSettings(2, 10_000))) {
            var first = message();
            var second = message();

            assertThat(queue.enqueue(first, 5_000)).isTrue();
            assertThat(queue.isEmpty()).isTrue();
            assertThat(queue.enqueue(second, 5_000)).isTrue();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (queue.size() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            try (var connection = DATA_SOURCE.getConnection(); var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT count(*), count(DISTINCT xmin::text) FROM sendium_outbound.async_batch_queue")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(2);
                assertThat(rows.getInt(2)).isEqualTo(1);
            }
            assertThat(queue.poll().serial).isEqualTo(first.serial);
            assertThat(queue.poll().serial).isEqualTo(second.serial);
        }
    }

    @Test
    @Timeout(10)
    void rejectedSecondInsertRollsBackAndReportsBothBufferedMessages() throws Exception {
        try (var warnings = new QueueWarnings();
             var connection = DATA_SOURCE.getConnection(); var statement = connection.createStatement()) {
            try (var queue = PostgresqlQueue.worker(DATA_SOURCE, "failed_batch", false,
                    () -> new EnqueueBatchSettings(2, 10_000))) {
                statement.execute("ALTER TABLE sendium_outbound.failed_batch_queue ADD CHECK (priority <> 3)");
                var first = message();
                first.priority = 1;
                var second = message();
                second.priority = 3;
                assertThat(queue.enqueue(first, 5_000)).isTrue();
                assertThat(queue.enqueue(second, 5_000)).isTrue();
            }

            try (var rows = statement.executeQuery("SELECT count(*) FROM sendium_outbound.failed_batch_queue")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isZero();
            }
            assertThat(warnings.messages).containsOnlyOnce(
                    "flushQueueBatch|error|queue:sendium_outbound.failed_batch_queue|items:2|reason:IllegalStateException");
        }
    }

    @Test
    @Timeout(10)
    void invalidReloadKeepsLastValidBatchSizeAndWarnsOnce() throws Exception {
        var size = new AtomicInteger(1);
        try (var warnings = new QueueWarnings()) {
            try (var queue = PostgresqlQueue.worker(DATA_SOURCE, "invalid_reload", false,
                    () -> new EnqueueBatchSettings(size.get(), 10_000))) {
                size.set(2);
                assertThat(queue.enqueue(message(), 5_000)).isTrue();
                assertThat(queue.enqueue(message(), 5_000)).isTrue();
                assertThat(queue.dequeue(4_000)).isNotNull();
                assertThat(queue.poll()).isNotNull();

                size.set(0);
                for (int i = 0; i < 4; i++) {
                    assertThat(queue.enqueue(message(), 5_000)).isTrue();
                }
            }

            try (var connection = DATA_SOURCE.getConnection(); var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT count(*) FROM sendium_outbound.invalid_reload_queue GROUP BY xmin::text")) {
                var batchSizes = new ArrayList<Integer>();
                while (rows.next()) {
                    batchSizes.add(rows.getInt(1));
                }
                assertThat(batchSizes).containsExactly(2, 2);
            }
            assertThat(warnings.messages).containsOnlyOnce(
                    "queueConfiguration|error|reason:invalidEnqueueBatchSettings|queue:sendium_outbound.invalid_reload_queue");
        }
    }

    @Test
    @Timeout(10)
    void dispatchEnqueueFlushesAnIncompleteBatchOnTheTimer() throws Exception {
        try (var queue = PostgresqlQueue.worker(DATA_SOURCE, "async_timer", false, () -> new EnqueueBatchSettings(50, 100))) {
            var item = message();
            assertThat(queue.enqueue(item, 5_000)).isTrue();
            assertThat(queue.dequeue(4_000)).isNotNull().extracting(message -> message.serial).isEqualTo(item.serial);
        }
    }

    @Test
    @Timeout(10)
    void closingTheWorkerQueueFlushesRequeuedWork() {
        var item = message();
        try (var queue = PostgresqlQueue.worker(DATA_SOURCE, "batch_close", false, () -> new EnqueueBatchSettings(50, 10_000))) {
            assertThat(queue.offer(item)).isTrue();
            var unsent = queue.poll();
            assertThat(unsent).isNotNull();
            assertThat(queue.enqueue(unsent, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)).isTrue();
            assertThat(queue.isEmpty()).isTrue();
        }

        var reopened = PostgresqlQueue.worker(DATA_SOURCE, "batch_close", false);
        assertThat(reopened.poll()).isNotNull().extracting(message -> message.serial).isEqualTo(item.serial);
    }

    @Test
    @Timeout(10)
    void runningBatchKeepsItsSettingsAndTheNextBatchUsesTheUpdate() throws Exception {
        var settings = new AtomicReference<>(new EnqueueBatchSettings(2, 10_000));
        var firstBatchStarted = new CountDownLatch(2);
        try (var queue = PostgresqlQueue.worker(DATA_SOURCE, "batch_reload", false, () -> {
            var snapshot = settings.get();
            firstBatchStarted.countDown();
            return snapshot;
        })) {
            var first = message();
            var second = message();
            var third = message();
            assertThat(queue.enqueue(first, 5_000)).isTrue();
            assertThat(firstBatchStarted.await(3, TimeUnit.SECONDS)).isTrue();

            settings.set(new EnqueueBatchSettings(1, 10_000));
            assertThat(queue.dequeue(150)).isNull();
            assertThat(queue.enqueue(second, 5_000)).isTrue();
            assertThat(queue.dequeue(4_000)).isNotNull().extracting(message -> message.serial).isEqualTo(first.serial);
            assertThat(queue.poll()).isNotNull().extracting(message -> message.serial).isEqualTo(second.serial);

            assertThat(queue.enqueue(third, 5_000)).isTrue();
            assertThat(queue.dequeue(4_000)).isNotNull().extracting(message -> message.serial).isEqualTo(third.serial);
        }
    }

    @Test
    void polledItemDoesNotSurviveRestart() {
        var queue = PostgresqlQueue.worker(DATA_SOURCE, "destructive", false);
        queue.offer(message());
        assertThat(queue.poll()).isNotNull();
        assertThat(PostgresqlQueue.worker(DATA_SOURCE, "destructive", false).poll()).isNull();
    }

    @Test
    void drainsOnlyRequestedRowsInSelectionOrder() {
        var accepted = PostgresqlQueue.accepted(DATA_SOURCE);
        var first = message();
        var second = message();
        var third = message();
        accepted.offer(first);
        accepted.offer(second);
        accepted.offer(third);

        var drained = new ArrayList<StandardMessage>();
        assertThat(accepted.drainTo(drained, 2)).isEqualTo(2);
        assertThat(drained).extracting(item -> item.serial).containsExactly(first.serial, second.serial);
        var reopened = PostgresqlQueue.accepted(DATA_SOURCE);
        assertThat(reopened.poll().serial).isEqualTo(third.serial);
        assertThat(reopened.poll()).isNull();
    }

    @Test
    void limitedDequeueLeavesUnselectedRowsAfterQueueGrows() throws Exception {
        try (var queue = PostgresqlQueue.worker(DATA_SOURCE, "limited_dequeue", false)) {
            var items = Stream.generate(PostgresqlQueueIT::message).limit(20).toList();
            assertThat(queue.offer(items.getFirst())).isTrue();
            try (var connection = DATA_SOURCE.getConnection(); var statement = connection.createStatement()) {
                statement.execute("ANALYZE sendium_outbound.limited_dequeue_queue");
            }
            items.stream().skip(1).forEach(item -> assertThat(queue.offer(item)).isTrue());
            assertThat(queue.poll().serial).isEqualTo(items.getFirst().serial);
            assertThat(queue.size()).isEqualTo(19);

            var drained = new ArrayList<StandardMessage>();
            assertThat(queue.drainTo(drained, 16)).isEqualTo(16);
            assertThat(drained).extracting(item -> item.serial)
                    .containsExactlyElementsOf(items.subList(1, 17).stream().map(item -> item.serial).toList());
            assertThat(queue.size()).isEqualTo(3);
        }
    }

    @Test
    void rollsBackWholeDrainIfAPayloadCannotBeDecoded() throws Exception {
        var queue = PostgresqlQueue.worker(DATA_SOURCE, "batch_rollback", false);
        var sms = message();
        queue.offer(sms);
        try (var connection = DATA_SOURCE.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO sendium_outbound.batch_rollback_queue (priority, payload) VALUES (0, '{}')");
        }

        var drained = new ArrayList<StandardMessage>();
        assertThatIllegalStateException().isThrownBy(() -> queue.drainTo(drained, 2));
        assertThat(drained).isEmpty();
        assertThat(queue.size()).isEqualTo(2);
        assertThat(queue.poll().serial).isEqualTo(sms.serial);
    }

    @Test
    void concurrentPollsReturnStoredItemOnlyOnce() throws Exception {
        var first = PostgresqlQueue.worker(DATA_SOURCE, "concurrent", false);
        var second = PostgresqlQueue.worker(DATA_SOURCE, "concurrent", false);
        var sms = message();
        first.offer(sms);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var left = executor.submit(() -> {
                start.await();
                return first.poll();
            });
            var right = executor.submit(() -> {
                start.await();
                return second.poll();
            });
            start.countDown();
            assertThat(Stream.of(left.get(5, TimeUnit.SECONDS), right.get(5, TimeUnit.SECONDS))
                    .filter(item -> item != null).map(item -> item.serial)).containsExactly(sms.serial);
        }
    }

    @Test
    void workerTablesAreIsolatedAndHonorConfiguredPriority() throws InterruptedException {
        var left = PostgresqlQueue.worker(DATA_SOURCE, "carrier_a", true);
        var right = PostgresqlQueue.worker(DATA_SOURCE, "carrier_b", false);
        var low = message();
        var high = message();
        low.priority = 1;
        high.priority = 9;
        left.offer(low);
        left.offer(high);
        right.offer(low);
        assertThat(left.dequeue(200).serial).isEqualTo(high.serial);
        assertThat(right.poll().serial).isEqualTo(low.serial);
        assertThat(right.poll()).isNull();
        assertThat(left.poll().serial).isEqualTo(low.serial);
        assertThat(left.dequeue(5)).isNull();
        assertThatIllegalArgumentException().isThrownBy(() -> PostgresqlQueue.worker(DATA_SOURCE, "accepted", false));
    }

    private static final class QueueWarnings extends Handler implements AutoCloseable {
        private final Logger logger = Logger.getLogger(PostgresqlQueue.class.getName());
        private final Level previousLevel = logger.getLevel();
        private final CopyOnWriteArrayList<String> messages = new CopyOnWriteArrayList<>();

        QueueWarnings() {
            logger.setLevel(Level.WARNING);
            logger.addHandler(this);
        }

        @Override
        public void publish(LogRecord record) {
            if (record.getLevel().intValue() == Level.WARNING.intValue()) {
                messages.add(record.getMessage());
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
            logger.removeHandler(this);
            logger.setLevel(previousLevel);
        }
    }

    private static StandardMessage message() {
        var message = new StandardMessage();
        message.serial = UUID.randomUUID().toString();
        message.dlrReturnMetadata = DlrReturnMetadata.smpp("account", "system", "from", "to");
        return message;
    }
}
