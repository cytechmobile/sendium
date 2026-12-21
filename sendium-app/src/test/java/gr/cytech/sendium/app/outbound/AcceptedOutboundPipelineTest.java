package gr.cytech.sendium.app.outbound;

import gr.cytech.sendium.auth.CredentialFileWatcher;
import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.http.KannelResource;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.InMemoryQueueProvider;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.worker.ClientDlr;
import gr.cytech.sendium.core.worker.ClientMo;
import gr.cytech.sendium.core.worker.ForwardMoService;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap;
import gr.cytech.sendium.core.worker.RawProviderDlr;
import gr.cytech.sendium.routing.RoutingFileParser;
import gr.cytech.sendium.routing.AbstractRoutingManager;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
import gr.cytech.sendium.routing.RoutingLookupResult;
import gr.cytech.sendium.routing.StandardOutboundDispatch;
import gr.cytech.sendium.routing.StandardRoutingManager;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AcceptedOutboundPipelineTest {
    @RegisterExtension
    static final QuarkusExtensionTest APP = new QuarkusExtensionTest()
            .withApplicationRoot(archive -> archive.addClasses(StandaloneOutboundPipeline.class,
                    KannelResource.class,
                    Beans.class))
            .overrideConfigKey("quarkus.arc.exclude-dependency.core.group-id", "gr.cytech")
            .overrideConfigKey("quarkus.arc.exclude-dependency.core.artifact-id", "sendium-core")
            .overrideConfigKey("sendium.message.accepted.capacity", "1")
            .overrideConfigKey("quarkus.http.test-port", "0");

    @TestHTTPResource("/sendsms") URI endpoint;
    @Inject Beans beans;
    @Inject InMemoryQueueProvider legacyQueues;

    @Test
    void ingressReturnsServiceUnavailableWhenAcceptedEnqueueTimesOut() throws Exception {
        beans.paused = true;
        URI uri = URI.create(endpoint + "?username=http-user&password=secret&from=Sender&to=306900000001&text=Hello");
        try (HttpClient client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofMillis(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS).plusSeconds(5)).GET().build();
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

    @Test
    void routesSmsAndDlrWorkWithTheSameRuleEngine() throws Exception {
        var rawReceipt = new RawProviderDlr(new ProviderCorrelationMap.Key("carrier", "id"), "provider", "client",
                "", StandardMessage.DLR_STAT_DELIVRD, "000", null);
        var metadata = DlrReturnMetadata.smpp("account", "client", "sender", "recipient");
        var clientReceipt = new ClientDlr(rawReceipt, new ProviderCorrelationMap.Correlation("source", metadata, Instant.now()));
        var mo = new ClientMo(null, ForwardMoService.ForwardFormat.JSON);
        var sms = new StandardMessage();
        var legacyReceipt = new StandardMessage();
        legacyReceipt.type = StandardMessage.MSG_DLR;
        beans.paused = false;

        assertThat(beans.accepted.offer(rawReceipt)).isTrue();
        assertThat(beans.correlatorQueue.dequeue(5_000)).isSameAs(rawReceipt);
        assertThat(beans.accepted.offer(clientReceipt)).isTrue();
        assertThat(beans.forwarderQueue.dequeue(5_000)).isSameAs(clientReceipt);
        assertThat(beans.accepted.offer(mo)).isTrue();
        assertThat(beans.moQueue.dequeue(5_000)).isSameAs(mo);
        assertThat(beans.accepted.offer(sms)).isTrue();
        assertThat(beans.workerQueue.dequeue(5_000)).isSameAs(sms);
        assertThat(beans.directSmppQueue.poll()).isNull();
        assertThat(beans.accepted.offer(legacyReceipt)).isTrue();
        assertThat(beans.directSmppQueue.dequeue(5_000)).isSameAs(legacyReceipt);
    }

    @Test
    void returnsUntouchedBatchItemsAfterRoutingMiss() throws Exception {
        var accepted = new Queue<StandardMessage>();
        var miss = new StandardMessage();
        var untouched = new StandardMessage();
        accepted.addAll(List.of(miss, untouched));
        var routing = mock(StandardRoutingManager.class);
        when(routing.lookupForLifecycle(miss)).thenReturn(mock(RoutingLookupResult.class));
        var metrics = new SimpleMeterRegistry();
        assertThat(StandardOutboundDispatch.dispatchAcceptedBatch(
                accepted, routing, metrics.counter("rejected"), 2)).isZero();
        assertThat(accepted.poll()).isSameAs(miss);
        assertThat(accepted.poll()).isSameAs(untouched);
        assertThat(accepted.poll()).isNull();
    }

    @Singleton
    public static class Beans {
        @Inject @Named("accepted") Queue<StandardMessage> accepted;
        final Queue<StandardMessage> workerQueue = new Queue<>();
        final Queue<StandardMessage> correlatorQueue = new Queue<>();
        final Queue<StandardMessage> forwarderQueue = new Queue<>();
        final Queue<StandardMessage> moQueue = new Queue<>();
        final Queue<StandardMessage> directSmppQueue = new Queue<>();
        volatile boolean paused = true;

        @Produces
        @Singleton
        StandardRoutingManager routing() throws Exception {
            var destination = worker("destination", workerQueue);
            var correlator = worker("correlator", correlatorQueue);
            var forwarder = worker("forwarder", forwarderQueue);
            var moForwarder = worker("moforwarder", moQueue);
            var directSmpp = worker("directsmpp", directSmppQueue);
            return new StandardRoutingManager() {
                {
                    var rules = RoutingFileParser.parseRoutingTable(List.of(
                            "correlator:workKind:equals:raw_provider_dlr",
                            "forwarder:workKind:equals:client_dlr",
                            "moforwarder:workKind:equals:provider_mo",
                            "directsmpp:type:==:" + StandardMessage.MSG_DLR,
                            "destination::default:"));
                    parseNewRoutingTable(rules, List.of(destination, correlator, forwarder, moForwarder, directSmpp));
                }
            };
        }

        @SuppressWarnings("unchecked")
        private AbstractOutWorker<StandardMessage> worker(String name, Queue<StandardMessage> queue) {
            AbstractOutWorker<StandardMessage> worker = mock(AbstractOutWorker.class);
            when(worker.getFullName()).thenReturn("test." + name);
            when(worker.getInstanceName()).thenReturn(name);
            when(worker.acceptsMessages()).thenReturn(true);
            when(worker.enqueue(any(), anyLong())).thenAnswer(call -> queue.enqueue(call.getArgument(0), call.getArgument(1)));
            return worker;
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
            var credentials = mock(CredentialFileWatcher.class);
            when(credentials.getValidCredentials()).thenReturn(java.util.Map.of("http-user",
                    new CredentialFileWatcher.Credential(CredentialFileWatcher.CredentialType.HTTP, null, null,
                            "http-user", "secret", null, java.util.Set.of())));
            return credentials;
        }
    }
}
