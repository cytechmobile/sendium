package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.core.smpp.client.SmppClientWorker;
import gr.cytech.sendium.core.worker.ManagedDlrStorage;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryOnlyOutboundFlowTest {
    @RegisterExtension
    static final QuarkusExtensionTest APP = application();

    @TestHTTPResource("/sendsms") URI sendsms;
    @ConfigProperty(name = "test.memory-provider.url") URI provider;
    @Inject ProviderCorrelationMap correlations;
    @Inject OutgoingWorkerManager workers;
    @Inject Instance<ManagedDlrStorage> legacyStorage;

    private static QuarkusExtensionTest application() {
        var fixture = new MemoryOnlyProviderFixture();
        var app = new QuarkusExtensionTest()
                .withApplicationRoot(archive -> archive.addClasses(StandaloneOutboundPipeline.class,
                        StandaloneOutboundPipeline.LifecycleRouting.class, StandaloneMessageSnapshot.class,
                        StandaloneMessageStorage.class, MessageStorageProfile.class,
                        MemoryOnlyProviderFixture.class, MemoryOnlyProviderFixture.Probe.class))
                .overrideConfigKey("sendium.message.accepted.enabled", "true")
                .overrideConfigKey("sendium.dlr.persistence.enabled", "false")
                .overrideConfigKey("quarkus.datasource.dlr.active", "false")
                .overrideConfigKey("quarkus.flyway.dlr.active", "false")
                .overrideConfigKey("quarkus.http.test-port", "0");
        return app.setBeforeAllCustomizer(() -> fixture.start().forEach(app::overrideRuntimeConfigKey))
                .setAfterUndeployListener(fixture::stop);
    }

    @Test
    void deliversSmsAndItsReceiptAndProviderMoWithoutDatabaseStorage() throws Exception {
        assertThat(legacyStorage.isUnsatisfied()).isTrue();
        try (var client = HttpClient.newHttpClient()) {
            assertThat(get(client, provider.resolve("/ready")).statusCode()).isEqualTo(200);
            String callback = URLEncoder.encode(provider.resolve("/dlr") + "?id=%I&provider=%F&status=%d",
                    StandardCharsets.UTF_8);
            var accepted = get(client, URI.create(sendsms +
                    "?username=test&password=secret&from=Sender&to=306900000001&text=memory-sms&dlr-mask=3&dlr-url=" + callback));
            assertThat(accepted.statusCode()).isEqualTo(202);
            String sourceId = accepted.body();
            assertThat(get(client, provider.resolve("/submitted")).body()).isEqualTo("memory-sms");

            var worker = workers.getWorkersCopy().stream().filter(SmppClientWorker.class::isInstance)
                    .map(SmppClientWorker.class::cast).findFirst().orElseThrow();
            var key = new ProviderCorrelationMap.Key(worker.getDlrProviderName(), "memory-sms-id");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (correlations.find(key).isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(correlations.find(key)).hasValueSatisfying(value -> assertThat(value.sourceId()).isEqualTo(sourceId));

            assertThat(get(client, provider.resolve("/send-dlr")).statusCode()).isEqualTo(200);
            assertThat(get(client, provider.resolve("/send-mo")).statusCode()).isEqualTo(200);
            assertThat(get(client, provider.resolve("/observed-dlr")).body())
                    .isEqualTo("id=" + sourceId + "&provider=memory-sms-id&status=1");
            assertThat(get(client, provider.resolve("/observed-mo")).body())
                    .contains("\"text\":\"memory-mo\"", "\"from\":\"306900000001\"", "\"messageCenter\":\"provider\"");
            assertThat(correlations.find(key)).isEmpty();
            assertThat(get(client, provider.resolve("/unexpected-callback")).statusCode()).isEqualTo(204);
        }
    }

    private static HttpResponse<String> get(HttpClient client, URI uri) throws Exception {
        return client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
