package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.PostgresqlQueue;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.smpp.client.SmppClientWorker;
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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
                        StandaloneOutboundPipeline.LifecycleRouting.class, StandaloneMessageSnapshot.class,
                        StandaloneMessageStorage.class, MessageStorageProfile.class, StandaloneQueueProvider.class,
                        StandaloneCorrelationStorage.class, MemoryOnlyProviderFixture.class, MemoryOnlyProviderFixture.Probe.class))
                .overrideConfigKey("sendium.message.accepted.enabled", "true")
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
            fixture.stop();
            POSTGRESQL.stop();
        });
    }

    @Test
    void correlatesWithPostgresqlMapAndMemoryQueues() throws Exception {
        assertThat(correlations).isInstanceOf(PostgresqlProviderCorrelationMap.class);
        assertThat(accepted).isNotInstanceOf(PostgresqlQueue.class);
        assertThat(workers.getWorkersCopy()).isNotEmpty()
                .allSatisfy(worker -> assertThat(worker.getMsgQueue()).isNotInstanceOf(PostgresqlQueue.class));
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, provider.resolve("/ready")).statusCode()).isEqualTo(200);
            String callback = URLEncoder.encode(provider.resolve("/dlr") + "?id=%I&provider=%F&status=%d",
                    StandardCharsets.UTF_8);
            var response = get(client, URI.create(sendsms +
                    "?username=test&password=secret&from=Sender&to=306900000001&text=memory-sms&dlr-mask=3&dlr-url=" + callback));
            assertThat(response.statusCode()).isEqualTo(202);
            assertThat(get(client, provider.resolve("/submitted")).body()).isEqualTo("memory-sms");

            var worker = workers.getWorkersCopy().stream().filter(SmppClientWorker.class::isInstance)
                    .map(SmppClientWorker.class::cast).findFirst().orElseThrow();
            var key = new ProviderCorrelationMap.Key(worker.getDlrProviderName(), "memory-sms-id");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (correlations.find(key).isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(correlations.find(key)).hasValueSatisfying(value -> assertThat(value.sourceId()).isEqualTo(response.body()));
            assertThat(get(client, provider.resolve("/send-dlr")).statusCode()).isEqualTo(200);
            assertThat(get(client, provider.resolve("/observed-dlr")).body())
                    .isEqualTo("id=" + response.body() + "&provider=memory-sms-id&status=1");
            long removalDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (correlations.find(key).isPresent() && System.nanoTime() < removalDeadline) {
                Thread.sleep(10);
            }
            assertThat(correlations.find(key)).isEmpty();
        }
    }

    private static HttpResponse<String> get(HttpClient client, URI uri) throws Exception {
        return client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
