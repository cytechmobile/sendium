package gr.cytech.sendium.app.outbound;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.FileQueue;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.worker.FileProviderCorrelationMap;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.InjectableInstance;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

class FileOutboundProfileTest {
    @RegisterExtension
    static final QuarkusExtensionTest APP = new FileOutboundProfileFixture().application(null);

    @Inject ProviderCorrelationMap correlations;
    @Inject OutgoingWorkerManager workers;
    @Inject @Named("accepted") Queue<StandardMessage> accepted;
    @Inject @DataSource("outbound") InjectableInstance<AgroalDataSource> outbound;
    @TestHTTPResource("/sendsms") URI sendsms;
    @ConfigProperty(name = "test.memory-provider.url") URI provider;

    @Test
    void forwardsReceiptWithAllFileStoresAndNoPostgresql() throws Exception {
        assertThat(outbound.getHandle().getBean().isActive()).isFalse();
        assertThat(correlations).isInstanceOf(FileProviderCorrelationMap.class);
        assertThat(accepted).isInstanceOf(FileQueue.class);
        assertThat(workers.getWorkersCopy()).hasSize(4)
                .allSatisfy(worker -> assertThat(worker.getMsgQueue()).isInstanceOf(FileQueue.class));
        FileOutboundProfileFixture.verifyDelivery(sendsms, provider, workers, correlations);
    }
}
