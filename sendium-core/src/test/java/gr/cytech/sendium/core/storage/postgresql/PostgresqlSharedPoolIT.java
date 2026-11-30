package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.worker.DlrStorageException;
import gr.cytech.sendium.core.worker.MessageState;
import gr.cytech.sendium.core.worker.PostgresqlDlrStorage;
import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import io.agroal.api.security.NamePrincipal;
import io.agroal.api.security.SimplePassword;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class PostgresqlSharedPoolIT extends PostgresqlStorageITSupport {
    @Test
    void concurrentProcessingRetainsObligations() throws Exception {
        var configuration = new AgroalDataSourceConfigurationSupplier()
                .connectionPoolConfiguration(pool -> pool.minSize(0).initialSize(0).maxSize(2)
                        .acquisitionTimeout(Duration.ofMillis(500))
                        .connectionFactoryConfiguration(factory -> factory.jdbcUrl(dataSource.getURL())
                                .principal(new NamePrincipal(dataSource.getUser()))
                                .credential(new SimplePassword(dataSource.getPassword()))));
        try (var pool = AgroalDataSource.from(configuration);
             var executor = Executors.newSingleThreadExecutor()) {
            var pending = new PostgresqlPendingMessageStore(pool, 2);
            var selected = new PostgresqlSelectedRouterStore(pending, 2);
            var routed = new PostgresqlRoutedWorkStore(pending, 2);
            try (var coordinator = new DefaultOutboundCoordinator<>(pending, selected, routed)) {
                coordinator.start(); // Outbound keeps one of the two pool sessions.
                var first = source();
                coordinator.accept(first, message(first, "requires handoff"));
                coordinator.selectToRouter(1);
                var take = coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                var recorded = coordinator.recordToRouted(take, new Destination<>("provider", take.message()));
                coordinator.takeFromRouted("provider", Duration.ZERO).orElseThrow();
                var dlr = new PostgresqlDlrStorage(pool);
                var state = new MessageState(first.value().toString(), "account", "system",
                        "sender", "recipient", "https://callback.test");
                state.setDeliveryChannel(MessageState.DeliveryChannel.HTTP);
                var second = source();
                try (var blocker = pool.getConnection()) {
                    var started = new CountDownLatch(1);
                    var handoff = CompletableFuture.runAsync(() -> {
                        started.countDown();
                        dlr.recordProviderAccepted(state, "provider", "pool-proof");
                    }, executor);
                    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                    // Existing outbound ownership must use its borrowed session, not reconnect.
                    coordinator.accept(second, message(second, "concurrent admission"));
                    var completion = coordinator.complete(recorded.id(), handoff).toCompletableFuture();
                    assertThatThrownBy(() -> completion.get(5, TimeUnit.SECONDS))
                            .hasRootCauseInstanceOf(java.sql.SQLException.class);
                    assertThatThrownBy(handoff::join).hasCauseInstanceOf(DlrStorageException.class);
                    assertThat(pending.find(first)).isPresent();
                    assertThat(pending.find(second)).isPresent();
                    assertThat(count("message_source")).isEqualTo(2);
                    assertThat(dlrCount(first.value().toString())).isZero();
                }
                dlr.recordProviderAccepted(state, "provider", "pool-proof");
                coordinator.complete(recorded.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
                assertThat(pending.find(first)).isEmpty();
                assertThat(dlr.getState(first.value().toString())).isPresent();
                assertThat(dlrCount(first.value().toString())).isOne();
                // The independent, concurrently acknowledged source was not consumed by the handoff retry.
                assertThat(coordinator.selectToRouter(1)).isOne();
                var remaining = coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                assertThat(remaining.sources()).containsExactly(second);
                coordinator.discard(remaining.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
                assertThat(count("message_source")).isZero();
                assertThat(count("message_execution")).isZero();
                System.out.println("postgresqlQualification|success|case:sharedPool|poolMaximum:2" +
                        "|rejectedHandoffRetainedSources:2|providerResubmissions:0|retainedDlr:1|remainingSources:0");
            }
        }
    }

    private static int dlrCount(String id) throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(
                "SELECT count(*) FROM sendium.dlr_message WHERE gateway_message_id = ?::uuid")) {
            statement.setString(1, id);
            try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }
}
