package gr.cytech.sendium.app.outbound;

import gr.cytech.sendium.core.dlr.ManagedDlrStorage;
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
import java.net.http.HttpClient;

import static gr.cytech.sendium.app.outbound.OutboundDelivery.get;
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
                .withApplicationRoot(archive -> archive.addClasses(StandaloneOutboundPipeline.class, StandaloneQueueProvider.class,
                        MemoryOnlyProviderFixture.class, MemoryOnlyProviderFixture.Probe.class, OutboundDelivery.class))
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
            var delivery = OutboundDelivery.submitAndSendReceipt(client, sendsms, provider, workers, correlations);
            assertThat(get(client, provider.resolve("/send-mo")).statusCode()).isEqualTo(200);
            delivery.verifyReceipt(client, provider);
            assertThat(get(client, provider.resolve("/observed-mo")).body())
                    .contains("\"text\":\"memory-mo\"", "\"from\":\"306900000001\"", "\"messageCenter\":\"provider\"");
            assertThat(correlations.find(delivery.key())).isEmpty();
            assertThat(get(client, provider.resolve("/unexpected-callback")).statusCode()).isEqualTo(204);
        }
    }
}
