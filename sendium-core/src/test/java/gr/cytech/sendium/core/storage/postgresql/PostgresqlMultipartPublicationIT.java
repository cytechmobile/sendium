package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.Selected;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.pending.MultipartMembership;
import gr.cytech.sendium.core.storage.pending.PendingMultipartRecovery;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.INVALID_TRANSITION;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.accept;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.part;
import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlMultipartPublicationIT extends PostgresqlStorageITSupport {
    @Test
    void publicationAdmissionRace() throws Exception {
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 64);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            pending.open();
            for (int index = 0; index < 24; index++) {
                var original = accept(pending, part(3, 1, "original"));
                var retainedDuplicate = accept(pending, part(3, 1, "retained duplicate"));
                var start = new CountDownLatch(1);
                var admission = executor.submit(() -> {
                    start.await();
                    return accept(pending, part(3, 1, "duplicate"));
                });
                var publication = executor.submit(() -> {
                    start.await();
                    pending.makeMultipartReady(Set.of(original.source()));
                    return true;
                });
                start.countDown();
                var later = admission.get(10, TimeUnit.SECONDS);
                assertThat(publication.get(10, TimeUnit.SECONDS)).isTrue();
                var selected = new ArrayList<Selected<StandardMessage>>();
                assertThat(pending.stageNext(Instant.now(), selected::add)).isTrue();
                var execution = selected.getFirst();
                assertThat(execution.message().body).isEqualTo("original");
                if (later.groupId().equals(original.groupId())) {
                    assertThat(execution.sources()).containsExactlyInAnyOrder(original.source(), retainedDuplicate.source(), later.source());
                } else {
                    assertThat(execution.sources()).containsExactlyInAnyOrder(original.source(), retainedDuplicate.source());
                    assertThat(pending.multipartGroup(later.groupId()).orElseThrow().originals()).containsExactly(later.source());
                    pending.complete(Set.of(later.source()));
                }
                pending.complete(execution.sources());
            }
            assertThat(count("message_source")).isZero();
        }
    }

    @Test
    void expiredIncompleteGroupRecovery() throws Exception {
        var clock = new PostgresqlMultipartIT.MutableClock();
        MultipartMembership first;
        MultipartMembership duplicate;
        MultipartMembership second;
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4, clock)) {
            pending.open();
            first = accept(pending, part(3, 1, "A"));
            duplicate = accept(pending, part(3, 1, "ignored duplicate"));
            second = accept(pending, part(3, 2, "B"));
        }
        clock.now.set(first.deadline());
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4, clock);
             var scheduler = Executors.newSingleThreadScheduledExecutor();
             var recovery = new PendingMultipartRecovery<>(pending, clock, scheduler, (sources, message) -> {
                 throw new AssertionError("indexed recovery must not invoke the payload publisher");
             })) {
            pending.open();
            recovery.reconstruct(1);
            assertThat(recovery.isReady()).isTrue();
            var work = new ArrayList<Selected<StandardMessage>>();
            assertThat(pending.stageNext(clock.instant(), work::add)).isTrue();
            assertThat(pending.stageNext(clock.instant(), work::add)).isTrue();
            assertThat(pending.stageNext(clock.instant(), work::add)).isFalse();
            assertThat(work).extracting(selected -> selected.message().body).containsExactly("A", "B");
            assertThat(work.getFirst().sources()).containsExactlyInAnyOrder(first.source(), duplicate.source());
            assertThat(work.getLast().sources()).containsExactly(second.source());
            assertThat(pending.dueMultipartGroups(clock.instant(), 1)).isEmpty();
        }
        // A restart reconstructs volatile claims from the same recipes, not a second publication.
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4, clock)) {
            pending.open();
            assertThat(count("message_execution")).isEqualTo(2);
            assertThat(pending.stageNext(clock.instant(), work -> pending.complete(work.sources()))).isTrue();
            assertThat(pending.stageNext(clock.instant(), work -> pending.complete(work.sources()))).isTrue();
            assertThat(count("multipart_group")).isZero();
        }
    }

    @Test
    void completedGroupReassemblesOriginalsAndCleansAllOccurrences() throws Exception {
        var clock = new PostgresqlMultipartIT.MutableClock();
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4, clock)) {
            pending.open();
            var first = accept(pending, part(2, 1, "A"));
            var duplicate = accept(pending, part(2, 1, "wrong"));
            var second = accept(pending, part(2, 2, "B"));
            assertThat(pending.dueMultipartGroups(clock.instant(), 1)).containsExactly(first.groupId());
            pending.makeMultipartReady(Set.of(second.source(), first.source()));
            assertThat(pending.stageNext(clock.instant(), selected -> {
                assertThat(selected.message().body).isEqualTo("AB");
                assertThat(selected.sources()).containsExactlyInAnyOrder(first.source(), duplicate.source(), second.source());
                assertReason(() -> pending.complete(Set.of(first.source(), duplicate.source())), INVALID_TRANSITION);
                pending.complete(selected.sources());
            })).isTrue();
            assertThat(count("multipart_member")).isZero();
            assertThat(count("multipart_group")).isZero();
            assertThat(count("message_execution_source")).isZero();
        }
    }

    @Test
    void publicationCommitFailuresRecoverOneCompleteBinding() throws Exception {
        for (var failure : new FaultDataSource.Failure[]{FaultDataSource.Failure.BEFORE_COMMIT, FaultDataSource.Failure.AFTER_COMMIT}) {
            var faults = configure(new FaultDataSource());
            Set<SourceId> originals;
            try (var pending = new PostgresqlPendingMessageStore(faults, 4)) {
                pending.open();
                var first = accept(pending, part(2, 1, "A"));
                accept(pending, part(2, 1, "duplicate"));
                var second = accept(pending, part(2, 2, "B"));
                originals = Set.of(first.source(), second.source());
                faults.next.set(failure);
                assertReason(() -> pending.makeMultipartReady(originals), UNAVAILABLE);
                assertThat(count("message_execution")).isEqualTo(failure == FaultDataSource.Failure.BEFORE_COMMIT ? 0 : 1);
                assertThat(count("message_execution_source")).isEqualTo(failure == FaultDataSource.Failure.BEFORE_COMMIT ? 0 : 3);
            }
            try (var pending = new PostgresqlPendingMessageStore(dataSource, 4)) {
                pending.open();
                pending.makeMultipartReady(originals);
                assertThat(count("message_execution")).isOne();
                assertThat(pending.stageNext(Instant.now(), work -> {
                    assertThat(work.message().body).isEqualTo("AB");
                    assertThat(work.sources()).hasSize(3);
                    pending.complete(work.sources());
                })).isTrue();
            }
        }
    }

    @Test
    void recoveryUnschedulesAlreadyOwnedGroupsWithoutBlockingDuePage() {
        var clock = new PostgresqlMultipartIT.MutableClock();
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 4, clock)) {
            pending.open();
            var first = accept(pending, part(2, 1, "A"));
            accept(pending, part(2, 2, "B"));
            pending.makeMultipartReady(Set.copyOf(pending.multipartSources(first.groupId())));
            var later = accept(pending, part(2, 1, "C"));
            accept(pending, part(2, 2, "D"));
            assertThat(pending.dueMultipartGroups(clock.instant(), 1)).containsExactly(first.groupId());
            assertThat(pending.multipartGroup(first.groupId())).isEmpty();
            assertThat(pending.dueMultipartGroups(clock.instant(), 1)).containsExactly(later.groupId());
        }
    }
}
