package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.pending.MultipartMembership;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.INVALID_TRANSITION;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlMultipartIT extends PostgresqlStorageITSupport {
    @Test
    void retainsAcceptedDuplicate() throws Exception {
        MultipartMembership original;
        MultipartMembership duplicate;
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3)) {
            pending.open();
            original = accept(pending, part(3, 1, "A"));
            duplicate = accept(pending, part(3, 1, "B"));
            assertThat(duplicate.originalSource()).isEqualTo(original.source());
            assertThat(duplicate.groupId()).isEqualTo(original.groupId());
            assertReason(() -> pending.complete(Set.of(original.source())), INVALID_TRANSITION);
            assertThat(count("message_source")).isEqualTo(2);
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3)) {
            pending.open();
            assertThat(pending.findMultipart(original.source())).contains(original);
            assertThat(pending.findMultipart(duplicate.source())).contains(duplicate);
            assertThat(pending.find(duplicate.source()).orElseThrow().body).isEqualTo("B");
            pending.makeMultipartReady(Set.of(original.source()));
            pending.makeMultipartReady(Set.of(original.source()));
            assertThat(count("message_execution")).isOne();
            assertThat(pending.stageNext(Instant.now(), selected -> {
                assertThat(selected.sources()).containsExactlyInAnyOrder(original.source(), duplicate.source());
                assertThat(selected.message().body).isEqualTo("A");
            })).isTrue();
            assertReason(() -> pending.complete(Set.of(duplicate.source())), INVALID_TRANSITION);
            pending.complete(Set.of(original.source(), duplicate.source()));
            assertThat(count("multipart_member")).isZero();
            assertThat(count("multipart_group")).isZero();
        }
    }

    @Test
    void fixedDeadlineSurvivesRestart() {
        var clock = new MutableClock();
        MultipartMembership first;
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4, clock)) {
            pending.open();
            first = accept(pending, part(3, 1, "A"));
            assertThat(first.deadline()).isEqualTo(clock.instant().plusSeconds(60));
        }
        clock.now.set(first.deadline().minusNanos(1));
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4, clock)) {
            pending.open();
            var secondMessage = part(3, 2, "B");
            var later = pending.admitPart(id(secondMessage), secondMessage, Duration.ofMinutes(5));
            assertThat(later.groupId()).isEqualTo(first.groupId());
            assertThat(later.deadline()).isEqualTo(first.deadline());
            assertThat(pending.dueMultipartGroups(clock.instant(), 1)).isEmpty();
            assertThat(pending.dueMultipartGroups(first.deadline(), 1)).containsExactly(first.groupId());
            clock.now.set(first.deadline());
            var next = accept(pending, part(3, 3, "C"));
            assertThat(next.groupId()).isNotEqualTo(first.groupId());
            assertThat(next.deadline()).isEqualTo(first.deadline().plusSeconds(60));
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4, clock)) {
            pending.open();
            assertThat(pending.findMultipart(first.source())).contains(first);
        }
    }

    @Test
    void unpublishedDuplicateCanCompleteWithoutItsOriginal() {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3)) {
            pending.open();
            var original = accept(pending, part(3, 1, "A"));
            var duplicate = accept(pending, part(3, 1, "B"));
            pending.complete(Set.of(duplicate.source()));
            assertThat(pending.find(original.source())).isPresent();
            assertThat(pending.find(duplicate.source())).isEmpty();
            var later = accept(pending, part(3, 2, "C"));
            assertThat(later.groupId()).isNotEqualTo(original.groupId());
        }
    }

    @Test
    void nullableAndLargeIdentityFieldsRemainExact() {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 5)) {
            pending.open();
            var firstMessage = part(3, 1, "A");
            firstMessage.owner_id = null;
            firstMessage.from = "s".repeat(12000);
            var first = accept(pending, firstMessage);
            var same = part(3, 2, "B");
            same.owner_id = null;
            same.from = firstMessage.from;
            assertThat(accept(pending, same).groupId()).isEqualTo(first.groupId());
            var empty = part(3, 2, "C");
            empty.owner_id = "";
            empty.from = firstMessage.from;
            assertThat(accept(pending, empty).groupId()).isNotEqualTo(first.groupId());
        }
    }

    @Test
    void admissionFailureLeavesNoPartialGroupAndUnknownCommitKeepsMembership() throws Exception {
        var faults = configure(new FaultDataSource());
        var message = part(3, 1, "A");
        try (var pending = new PostgresqlPendingMessageStore(faults, 2)) {
            pending.open();
            faults.next.set(FaultDataSource.Failure.BEFORE_COMMIT);
            assertReason(() -> accept(pending, message), UNAVAILABLE);
            assertThat(count("multipart_group")).isZero();
            assertThat(count("multipart_member")).isZero();
            assertThat(count("message_source")).isZero();
        }
        try (var pending = new PostgresqlPendingMessageStore(faults, 2)) {
            pending.open();
            faults.next.set(FaultDataSource.Failure.AFTER_COMMIT);
            assertReason(() -> accept(pending, message), UNAVAILABLE);
            assertThat(count("multipart_member")).isOne();
        }
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 2)) {
            pending.open();
            var saved = pending.findMultipart(id(message)).orElseThrow();
            var retry = part(3, 2, "replacement");
            retry.serial = message.serial;
            assertThat(accept(pending, retry)).isEqualTo(saved);
            assertThat(pending.find(saved.source()).orElseThrow().body).isEqualTo("A");
        }
    }

    static StandardMessage part(int total, int ordinal, String body) {
        SourceId source = new SourceId(UUID.randomUUID());
        var message = message(source, body);
        message.owner_id = "account";
        message.systemId = "system";
        message.binheader = "0500037F%02X%02X".formatted(total, ordinal);
        return message;
    }

    static SourceId id(StandardMessage message) {
        return new SourceId(UUID.fromString(message.serial));
    }

    static MultipartMembership accept(PostgresqlPendingMessageStore pending, StandardMessage message) {
        return pending.admitPart(id(message), message, Duration.ofSeconds(60));
    }

    static final class MutableClock extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-27T12:00:00.123456789Z"));

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
