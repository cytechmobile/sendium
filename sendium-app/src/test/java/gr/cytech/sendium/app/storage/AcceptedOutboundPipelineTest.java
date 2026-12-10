package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.auth.CredentialFileWatcher;
import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.http.KannelResource;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.InMemoryQueueProvider;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.routing.AbstractRoutingManager;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
import gr.cytech.sendium.routing.RoutingLookupResult;
import gr.cytech.sendium.routing.StandardRoutingManager;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AcceptedOutboundPipelineTest {
    @RegisterExtension
    static final QuarkusExtensionTest APP = new QuarkusExtensionTest()
            .withApplicationRoot(archive -> archive.addClasses(StandaloneOutboundPipeline.class,
                    StandaloneOutboundPipeline.LifecycleRouting.class, StandaloneMessageSnapshot.class,
                    StandaloneMessageStorage.class, MessageStorageProfile.class, KannelResource.class,
                    Beans.class, MessageLifecycleHttpTest.Credentials.class))
            .overrideConfigKey("quarkus.arc.exclude-dependency.core.group-id", "gr.cytech")
            .overrideConfigKey("quarkus.arc.exclude-dependency.core.artifact-id", "sendium-core")
            .overrideConfigKey("quarkus.http.test-port", "0");

    @TestHTTPResource("/sendsms") URI endpoint;
    @Inject Beans beans;
    @Inject InMemoryQueueProvider legacyQueues;

    @Test
    void ingressDoesNotAcknowledgeARejectedAcceptedOffer() throws Exception {
        URI uri = URI.create(endpoint + "?username=http-user&password=secret&from=Sender&to=306900000001&text=Hello");
        try (HttpClient client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build();
            var first = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(first.statusCode()).isEqualTo(202);
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(503);
            assertThat(legacyQueues.getRouterQueue().isEmpty()).isTrue();

            beans.paused = false;
            var dispatched = beans.workerQueue.dequeue(5_000);
            assertThat(dispatched).isNotNull();
            assertThat(dispatched.serial).isEqualTo(first.body());
            assertThat(dispatched.body).isEqualTo("Hello");
            assertThat(beans.accepted.isEmpty()).isTrue();
        }
    }

    @Singleton
    public static class Beans {
        final Queue<StandardMessage> accepted = new Queue<>(new LinkedBlockingQueue<>(1));
        final Queue<StandardMessage> workerQueue = new Queue<>();
        volatile boolean paused = true;

        @Produces
        @Singleton
        @Named("accepted")
        Queue<StandardMessage> acceptedQueue() {
            return accepted;
        }

        @Produces
        @Singleton
        @SuppressWarnings("unchecked")
        StandardRoutingManager routing() throws Exception {
            AbstractOutWorker<StandardMessage> worker = mock(AbstractOutWorker.class);
            when(worker.offer(any())).thenAnswer(call -> workerQueue.offer(call.getArgument(0)));
            var routing = mock(StandardRoutingManager.class);
            when(routing.lookupForLifecycle(any())).thenReturn(new RoutingLookupResult(List.of(worker), true));
            return routing;
        }

        @Produces
        @Singleton
        SendiumConfigurationHandler configuration() {
            var configuration = mock(SendiumConfigurationHandler.class);
            when(configuration.getBlnPrpt(AbstractRoutingManager._pause)).thenAnswer(call -> paused);
            return configuration;
        }

        @Produces
        @Singleton
        OutgoingWorkerManager workers() {
            var workers = mock(OutgoingWorkerManager.class);
            when(workers.stop()).thenReturn(true);
            return workers;
        }

        @Produces
        @Singleton
        InMemoryQueueProvider legacyQueues() {
            return new InMemoryQueueProvider();
        }

        @Produces
        @Singleton
        CredentialFileWatcher credentials() {
            return new MessageLifecycleHttpTest.Credentials();
        }
    }
}
