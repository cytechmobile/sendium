package gr.cytech.sendium.core.storage.postgresql;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.CAPACITY_EXCEEDED;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlStorageDiagnosticsIT extends PostgresqlStorageITSupport {
    @Test
    void boundedSanitizedDiagnostics() {
        var logs = new ArrayList<String>();
        var logger = Logger.getLogger(PostgresqlPendingMessageStore.class.getName());
        Level previous = logger.getLevel();
        var capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logs.add(record instanceof ExtLogRecord extended ? extended.getFormattedMessage() :
                        new SimpleFormatter().formatMessage(record));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
        var metrics = new SimpleMeterRegistry();
        var faults = configure(new FaultDataSource());
        try (var pending = new PostgresqlPendingMessageStore(faults, 1, Clock.systemUTC(), metrics)) {
            assertThat(metrics.get("sendium.sms.pending.sources").gauge().value()).isNaN();
            pending.open();
            var first = source();
            var secret = message(first, "private-body|\r\npayload");
            secret.from = "private-sender|\r\nvalue";
            pending.admit(first, secret);
            var other = source();
            assertReason(() -> pending.admit(other, message(other, "rejected-body")), CAPACITY_EXCEEDED);
            assertThat(pending.status().backend()).isEqualTo("postgresql");
            assertThat(metrics.get("sendium.sms.pending.sources").gauge().value()).isEqualTo(1);
            assertThat(metrics.get(PostgresqlPendingMessageStore.OPERATION_METRIC)
                    .tag("operation", "admit").tag("outcome", "success").timer().count()).isOne();
            assertThat(metrics.get(PostgresqlPendingMessageStore.OPERATION_METRIC)
                    .tag("operation", "admit").tag("outcome", "error").tag("reason", "CAPACITY_EXCEEDED").timer().count()).isOne();
            pending.complete(Set.of(first));
            assertThat(metrics.get("sendium.sms.pending.sources").gauge().value()).isZero();
            faults.next.set(FaultDataSource.Failure.AFTER_COMMIT);
            var ambiguous = source();
            assertReason(() -> pending.admit(ambiguous, message(ambiguous, "ambiguous private payload")), UNAVAILABLE);
            assertThat(metrics.get("sendium.sms.pending.sources").gauge().value()).isNaN();
            assertThat(metrics.getMeters()).allSatisfy(meter -> {
                assertThat(meter.getId().getTags()).allSatisfy(tag -> {
                    assertThat(tag.getKey()).isIn("backend", "operation", "outcome", "reason");
                    assertThat(tag.getValue()).doesNotContain(first.value().toString(), "private", "|", "\r", "\n");
                });
            });
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(previous);
            metrics.close();
        }
        assertThat(logs).isNotEmpty().allSatisfy(line -> assertThat(line)
                .matches("[A-Za-z]+\\|[a-z]+(\\|[A-Za-z]+:[^|\\r\\n]*)*")
                .doesNotContain("private", "payload", "password", "jdbc:"));
    }
}
