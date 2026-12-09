package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundDlrPolicy;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.memory.MemoryRoutedWorkStore;
import gr.cytech.sendium.core.storage.memory.MemorySelectedRouterStore;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlPendingMessageStore;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlPendingProfileTest {
    private static final MessageStorageProfile PROFILE = new MessageStorageProfile("postgresql", "memory", "memory");

    @Test
    void restoresAcceptedSourcesBeforeReselectingAndRejectsAnotherOwner() throws Exception {
        try (var database = new PostgresqlPendingTestSupport()) {
            database.migrate();
            var config = new SmallRyeConfigBuilder().build();
            var source = new SourceId(UUID.randomUUID());
            try (var before = StandaloneOutboundPipeline.coordinator(PROFILE, config, null, OutboundDlrPolicy.UNRESTRICTED, database.source)) {
                before.accept(source, message(source));
                assertThat(before.isReady()).isTrue();
                assertThatThrownBy(() -> StandaloneOutboundPipeline.coordinator(
                        PROFILE, config, null, OutboundDlrPolicy.UNRESTRICTED, database.source))
                        .hasMessageContaining("databaseAlreadyOwned");
                assertThat(before.selectToRouter(1)).isOne();
                before.takeForRouting(Duration.ZERO).orElseThrow().message().body = "volatile projection";
            }
            try (var after = StandaloneOutboundPipeline.coordinator(PROFILE, config, null, OutboundDlrPolicy.UNRESTRICTED, database.source)) {
                assertThat(after.isReady()).isTrue();
                assertThat(after.selectToRouter(1)).isOne();
                var selected = after.takeForRouting(Duration.ZERO).orElseThrow();
                assertThat(selected.sources()).containsExactly(source);
                assertThat(selected.message().body).isEqualTo("accepted");
            }
        }
    }

    @Test
    void admissionWaitsForRecovery() throws Exception {
        try (var database = new PostgresqlPendingTestSupport(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            database.migrate();
            var scanning = new CountDownLatch(1);
            var proceed = new CountDownLatch(1);
            var admissionAttempted = new CountDownLatch(1);
            var blockingSource = new PGSimpleDataSource() {
                @Override
                public Connection getConnection() throws SQLException {
                    Connection real = database.source.getConnection();
                    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                            (proxy, method, arguments) -> {
                                if (method.getName().equals("prepareStatement") && arguments[0].toString().contains("AS member_source")) {
                                    scanning.countDown();
                                    if (!proceed.await(10, TimeUnit.SECONDS)) {
                                        throw new SQLException("timed out waiting for test recovery gate");
                                    }
                                }
                                try {
                                    return method.invoke(real, arguments);
                                } catch (InvocationTargetException failure) {
                                    throw failure.getCause();
                                }
                            });
                }
            };
            var pending = new PostgresqlPendingMessageStore(blockingSource, 2);
            try (var coordinator = new DefaultOutboundCoordinator<>(pending, new MemorySelectedRouterStore<>(pending, 2),
                    new MemoryRoutedWorkStore<StandardMessage>(2, StandaloneMessageSnapshot::copy))) {
                var starting = executor.submit(coordinator::start);
                try {
                    assertThat(scanning.await(5, TimeUnit.SECONDS)).isTrue();
                    var health = new MessageStorageReadiness();
                    health.coordinator = coordinator;
                    assertThat(health.call().getStatus()).isEqualTo(HealthCheckResponse.Status.DOWN);
                    var source = new SourceId(UUID.randomUUID());
                    var admitting = executor.submit(() -> {
                        admissionAttempted.countDown();
                        return coordinator.accept(source, message(source));
                    });
                    assertThat(admissionAttempted.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(admitting.isDone()).isFalse();
                    assertThat(database.retained()).isZero();
                    proceed.countDown();
                    starting.get(5, TimeUnit.SECONDS);
                    assertThat(admitting.get(5, TimeUnit.SECONDS)).isEqualTo(source);
                    assertThat(health.call().getStatus()).isEqualTo(HealthCheckResponse.Status.UP);
                } finally {
                    proceed.countDown();
                }
            }
        }
    }

    @Test
    void handoffFailureRetainsSource() throws Exception {
        try (var database = new PostgresqlPendingTestSupport()) {
            database.migrate();
            try (var coordinator = StandaloneOutboundPipeline.coordinator(
                    PROFILE, new SmallRyeConfigBuilder().build(), null, OutboundDlrPolicy.UNRESTRICTED, database.source)) {
                var source = new SourceId(UUID.randomUUID());
                coordinator.accept(source, message(source));
                assertThat(coordinator.selectToRouter(1)).isOne();
                var selected = coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                coordinator.recordToRouted(selected, new Destination<>("provider", selected.message()));
                var routed = coordinator.takeFromRouted("provider", Duration.ZERO).orElseThrow();
                var failed = coordinator.complete(routed.id(), CompletableFuture.failedFuture(new IllegalStateException("tracking unavailable")));
                assertThatThrownBy(() -> failed.toCompletableFuture().join()).hasRootCauseMessage("tracking unavailable");
                assertThat(database.retained()).isOne();
                assertThat(coordinator.takeFromRouted("provider", Duration.ZERO)).isEmpty();
                coordinator.complete(routed.id(), CompletableFuture.completedFuture(null)).toCompletableFuture().join();
                assertThat(database.retained()).isZero();
            }
        }
    }

    @Test
    void missingDatasourceNeverFallsBackToMemory() {
        assertThatThrownBy(() -> StandaloneOutboundPipeline.coordinator(PROFILE, new SmallRyeConfigBuilder().build()))
                .hasMessageContaining("missingSharedDatasource").hasMessageContaining("fallback:none");
    }

    private static StandardMessage message(SourceId source) {
        var message = new StandardMessage();
        message.serial = source.value().toString();
        message.body = "accepted";
        return message;
    }
}
