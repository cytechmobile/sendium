package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundWork.Assignment;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.Routed;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import static gr.cytech.sendium.core.storage.OutboundStage.State.FAILED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlAtomicCompletionIT extends PostgresqlStorageITSupport {
    @Test
    void retainsSourcesUntilHandoff() throws Exception {
        try (var fixture = new Fixture(dataSource)) {
            var handoff = new CompletableFuture<Void>();
            var completion = fixture.coordinator.complete(fixture.work.id(), handoff).toCompletableFuture();
            assertThat(completion).isNotDone();
            assertThat(count("message_source")).isOne();
            assertThat(count("message_execution")).isOne();
            handoff.complete(null);
            completion.join();
            assertThat(count("message_source")).isZero();
            assertThat(count("message_execution")).isZero();
        }
    }

    @Test
    void recoversUncertainCleanupCommit() throws Exception {
        var faults = configure(new FaultDataSource());
        try (var fixture = new Fixture(faults)) {
            faults.next.set(FaultDataSource.Failure.AFTER_COMMIT);
            assertThatThrownBy(() -> fixture.coordinator.complete(fixture.work.id(), CompletableFuture.completedStage(null))
                    .toCompletableFuture().join()).hasCauseInstanceOf(OutboundStorageException.class);
            assertThat(fixture.pending.status().state()).isEqualTo(FAILED);
            assertThat(count("message_source")).isZero();
            assertThat(count("message_execution")).isZero();
        }
        var pending = new PostgresqlPendingMessageStore(dataSource, 1);
        try (var recovered = new DefaultOutboundCoordinator<>(pending, new PostgresqlSelectedRouterStore(pending, 1),
                new PostgresqlRoutedWorkStore(pending, 1))) {
            recovered.start();
            assertThat(recovered.selectToRouter(1)).isZero();
            assertThat(recovered.takeFromRouted("provider", Duration.ZERO)).isEmpty();
        }
    }

    @Test
    void rollbackRetainsOwnership() throws Exception {
        var faults = configure(new FaultDataSource());
        Routed<StandardMessage> work;
        try (var fixture = new Fixture(faults)) {
            work = fixture.work;
            faults.next.set(FaultDataSource.Failure.BEFORE_COMMIT);
            assertThatThrownBy(() -> fixture.coordinator.complete(work.id(), CompletableFuture.completedStage(null))
                    .toCompletableFuture().join()).hasCauseInstanceOf(OutboundStorageException.class);
            assertThat(fixture.pending.status().state()).isEqualTo(FAILED);
            assertThat(count("message_source")).isOne();
            assertThat(count("message_execution")).isOne();
            assertThat(count("message_execution_source")).isOne();
        }
        var pending = new PostgresqlPendingMessageStore(dataSource, 1);
        try (var recovered = new DefaultOutboundCoordinator<>(pending, new PostgresqlSelectedRouterStore(pending, 1),
                new PostgresqlRoutedWorkStore(pending, 1))) {
            recovered.start();
            assertThat(recovered.selectToRouter(1)).isZero();
            var taken = recovered.takeFromRouted("provider", Duration.ZERO).orElseThrow();
            assertThat(taken.id()).isEqualTo(work.id());
            assertThat(taken.message().body).isEqualTo("retained");
            recovered.complete(taken.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
            assertThat(count("message_source")).isZero();
            assertThat(count("message_execution")).isZero();
        }
    }

    @Test
    void committedCleanupFreesBothStoreCapacities() throws Exception {
        try (var fixture = new Fixture(dataSource)) {
            fixture.coordinator.complete(fixture.work.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
            var source = source();
            fixture.pending.admit(source, message(source, "reused"));
            assertThat(fixture.selected.selectToRouter(1)).isOne();
            var selected = fixture.selected.take(Duration.ZERO).orElseThrow();
            var work = fixture.routed.record(new Assignment<>(
                    selected.id(), selected.sources(), new Destination<>("provider", selected.message())));
            fixture.selected.markRouted(selected.id());
            assertThat(fixture.routed.take("provider", Duration.ZERO).orElseThrow().id()).isEqualTo(work.id());
        }
    }

    /** Stops background polling before fault injection; closes stores to model process replacement. */
    private static final class Fixture implements AutoCloseable {
        private final PostgresqlPendingMessageStore pending;
        private final PostgresqlSelectedRouterStore selected;
        private final PostgresqlRoutedWorkStore routed;
        private final DefaultOutboundCoordinator<StandardMessage> coordinator;
        private final Routed<StandardMessage> work;

        private Fixture(PGSimpleDataSource source) throws Exception {
            pending = new PostgresqlPendingMessageStore(source, 1);
            selected = new PostgresqlSelectedRouterStore(pending, 1);
            routed = new PostgresqlRoutedWorkStore(pending, 1);
            coordinator = new DefaultOutboundCoordinator<>(pending, selected, routed);
            try {
                coordinator.start();
                var identity = source();
                coordinator.accept(identity, message(identity, "retained"));
                assertThat(coordinator.selectToRouter(1)).isOne();
                var taken = coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                work = coordinator.recordToRouted(taken, new Destination<>("provider", taken.message()));
                assertThat(coordinator.takeFromRouted("provider", Duration.ZERO).orElseThrow().id()).isEqualTo(work.id());
                coordinator.beginShutdown();
            } catch (Exception | Error failure) {
                close();
                throw failure;
            }
        }

        @Override
        public void close() {
            coordinator.beginShutdown();
            try {
                routed.close();
            } finally {
                try {
                    selected.close();
                } finally {
                    pending.close();
                }
            }
        }
    }
}
