package gr.cytech.sendium.app.outbound;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.FileQueue;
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

import static org.assertj.core.api.Assertions.assertThat;

class MixedOutboundStorageProfileIT {
    @RegisterExtension
    static final QuarkusExtensionTest APP = new FileOutboundProfileFixture()
            .application(new PostgreSQLContainer("postgres:17-alpine"));

    @Inject ProviderCorrelationMap correlations;
    @Inject OutgoingWorkerManager workers;
    @Inject @Named("accepted") Queue<StandardMessage> accepted;
    @TestHTTPResource("/sendsms") URI sendsms;
    @ConfigProperty(name = "test.memory-provider.url") URI provider;

    @Test
    void routesAndCorrelatesWithMixedBackends() throws Exception {
        assertThat(accepted).isInstanceOf(FileQueue.class);
        assertThat(correlations).isInstanceOf(PostgresqlProviderCorrelationMap.class);
        assertThat(queue("provider")).isInstanceOf(PostgresqlQueue.class);
        assertThat(queue("dlrforward")).isInstanceOf(FileQueue.class);
        assertThat(queue("correlate")).isExactlyInstanceOf(Queue.class);
        FileOutboundProfileFixture.verifyDelivery(sendsms, provider, workers, correlations);
    }

    private Queue<?> queue(String workerName) {
        return workers.getWorkersCopy().stream().filter(worker -> workerName.equals(worker.getInstanceName()))
                .findFirst().orElseThrow().getMsgQueue();
    }
}
