package gr.cytech.sendium.app.outbound;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.PostgresqlQueue;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.worker.PostgresqlProviderCorrelationMap;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlCorrelationProfileIT {
    private static final PostgreSQLContainer POSTGRESQL = new PostgreSQLContainer("postgres:17-alpine");

    @RegisterExtension
    static final QuarkusExtensionTest APP = application();

    @Inject ProviderCorrelationMap correlations;
    @Inject OutgoingWorkerManager workers;
    @Inject @Named("accepted") Queue<StandardMessage> accepted;
    @TestHTTPResource("/sendsms") URI sendsms;
    @ConfigProperty(name = "test.memory-provider.url") URI provider;

    private static QuarkusExtensionTest application() {
        var fixture = new MemoryOnlyProviderFixture();
        var app = new QuarkusExtensionTest()
                .withApplicationRoot(archive -> archive.addClasses(StandaloneOutboundPipeline.class,
                        StandaloneQueueProvider.class,
                        StandaloneCorrelationStorage.class, MemoryOnlyProviderFixture.class, MemoryOnlyProviderFixture.Probe.class,
                        OutboundDelivery.class))
                .overrideConfigKey("sendium.message.provider-correlation.backend", "postgresql")
                .overrideConfigKey("sendium.dlr.persistence.enabled", "false")
                .overrideConfigKey("quarkus.datasource.dlr.active", "false")
                .overrideConfigKey("quarkus.flyway.dlr.active", "false")
                .overrideConfigKey("quarkus.datasource.outbound.db-kind", "postgresql")
                .overrideConfigKey("quarkus.datasource.outbound.devservices.enabled", "false")
                .overrideConfigKey("quarkus.flyway.outbound.locations", "db/sendium-outbound/postgresql")
                .overrideConfigKey("quarkus.flyway.outbound.schemas", "sendium_outbound")
                .overrideConfigKey("quarkus.flyway.outbound.migrate-at-start", "true")
                .overrideConfigKey("quarkus.http.test-port", "0");
        return app.setBeforeAllCustomizer(() -> {
            POSTGRESQL.start();
            app.overrideRuntimeConfigKey("quarkus.datasource.outbound.jdbc.url", POSTGRESQL.getJdbcUrl());
            app.overrideRuntimeConfigKey("quarkus.datasource.outbound.username", POSTGRESQL.getUsername());
            app.overrideRuntimeConfigKey("quarkus.datasource.outbound.password", POSTGRESQL.getPassword());
            fixture.start().forEach(app::overrideRuntimeConfigKey);
        }).setAfterUndeployListener(() -> {
            try (POSTGRESQL) {
                fixture.stop();
            }
        });
    }

    @Test
    void correlatesWithPostgresqlMapAndMemoryQueues() throws Exception {
        assertThat(correlations).isInstanceOf(PostgresqlProviderCorrelationMap.class);
        assertThat(accepted).isNotInstanceOf(PostgresqlQueue.class);
        assertThat(workers.getWorkersCopy()).isNotEmpty()
                .allSatisfy(worker -> assertThat(worker.getMsgQueue()).isNotInstanceOf(PostgresqlQueue.class));
        try (var client = HttpClient.newHttpClient()) {
            var delivery = OutboundDelivery.submitAndSendReceipt(client, sendsms, provider, workers, correlations);
            delivery.verifyReceipt(client, provider);
            long removalDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (correlations.find(delivery.key()).isPresent() && System.nanoTime() < removalDeadline) {
                Thread.sleep(10);
            }
            assertThat(correlations.find(delivery.key())).isEmpty();
        }
    }
}
