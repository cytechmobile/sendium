package gr.cytech.sendium.routing;

import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.worker.OutboundProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StandardOutboundDispatchTest {
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

    @AfterEach
    void closeMetrics() {
        metrics.close();
    }

    @Test
    void pollRemovesDispatchedSmsFromAccepted() throws Exception {
        var accepted = new Queue<StandardMessage>();
        var workerQueue = new Queue<StandardMessage>();
        var provider = worker();
        when(provider.offer(any())).thenAnswer(call -> workerQueue.offer(call.getArgument(0)));
        var routing = mock(StandardRoutingManager.class);
        var message = message("hello");
        when(routing.lookupForLifecycle(message)).thenReturn(new RoutingLookupResult(List.of(provider), true));
        accepted.offer(message);

        var rejected = metrics.counter("rejected");
        assertThat(StandardOutboundDispatch.dispatchAccepted(accepted, routing, rejected)).isTrue();
        assertThat(accepted.poll()).isNull();
        assertThat(workerQueue.poll()).isSameAs(message);
        assertThat(workerQueue.poll()).isNull();
        assertThat(rejected.count()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void requeuesProviderRetryWithSameSourceId() throws Exception {
        var accepted = new Queue<StandardMessage>();
        OutboundProvider<StandardMessage> provider = mock(OutboundProvider.class, CALLS_REAL_METHODS);
        var original = message("original");
        var retry = message("prepared retry");
        when(provider.submitPrepared(any(), any(), anyBoolean())).thenAnswer(call -> {
            OutboundProvider.Retry<StandardMessage> callback = call.getArgument(1);
            callback.retry(retry, false).toCompletableFuture().join();
            return CompletableFuture.completedStage(null);
        });

        provider.submitFromAccepted(original, accepted);

        assertThat(accepted.poll()).isSameAs(retry);
        assertThat(retry.serial).isEqualTo(original.serial);
        assertThat(accepted.poll()).isNull();
    }

    @Test
    void workerOfferRejectionIsCountedAndDoesNotStallDispatch() throws Exception {
        var accepted = new Queue<StandardMessage>();
        var provider = worker();
        var routing = mock(StandardRoutingManager.class);
        when(routing.lookupForLifecycle(any())).thenReturn(new RoutingLookupResult(List.of(provider), true));
        var first = message("rejected");
        var second = message("offered");
        when(provider.offer(same(first))).thenReturn(false);
        when(provider.offer(same(second))).thenReturn(true);
        accepted.offer(first);
        accepted.offer(second);

        var rejected = metrics.counter("rejected");
        assertThat(StandardOutboundDispatch.dispatchAccepted(accepted, routing, rejected)).isTrue();
        assertThat(StandardOutboundDispatch.dispatchAccepted(accepted, routing, rejected)).isTrue();
        verify(provider).offer(same(first));
        verify(provider).offer(same(second));
        assertThat(accepted.isEmpty()).isTrue();
        assertThat(rejected.count()).isEqualTo(1);
    }

    @Test
    void routingMissReturnsMessageToAcceptedWithoutCountingWorkerRejection() throws Exception {
        var accepted = new Queue<StandardMessage>();
        var routing = mock(StandardRoutingManager.class);
        var message = message("no route");
        when(routing.lookupForLifecycle(message)).thenReturn(RoutingLookupResult.EMPTY_RESULT);
        accepted.offer(message);

        var rejected = metrics.counter("rejected");
        assertThat(StandardOutboundDispatch.dispatchAccepted(accepted, routing, rejected)).isFalse();
        assertThat(accepted.poll()).isSameAs(message);
        assertThat(rejected.count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void copiedRouteRemainsAvailableToEmbeddedRoutingButNotAccepted(boolean nested) throws Exception {
        var accepted = new Queue<StandardMessage>();
        var provider = worker();
        when(provider.getFullName()).thenReturn("smpp.provider");
        when(provider.getInstanceName()).thenReturn("provider");
        when(provider.acceptsMessages()).thenReturn(true);
        var routes = nested ? List.of("second::default:", "[second]", "+provider::default:")
                : List.of("+provider::default:");
        var routing = new StandardRoutingManager();
        routing.parseNewRoutingTable(RoutingFileParser.parseRoutingTable(routes), List.of(provider));
        var message = message("hello");
        accepted.offer(message);

        assertThat(routing.lookupRoutingForMessage(message("embedded"), routing.getTargets().defaultTable)
                .getDestinations()).containsExactly(provider);
        var rejected = metrics.counter("rejected");
        assertThatThrownBy(() -> StandardOutboundDispatch.dispatchAccepted(accepted, routing, rejected))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("copiedRouteUnsupported");
        verify(provider, never()).offer(any());
        assertThat(rejected.count()).isZero();

        routing.parseNewRoutingTable(RoutingFileParser.parseRoutingTable(List.of("provider::default:")), List.of(provider));
        when(provider.offer(message)).thenReturn(true);
        assertThat(StandardOutboundDispatch.dispatchAccepted(accepted, routing, rejected)).isTrue();
        verify(provider).offer(message);
        assertThat(accepted.isEmpty()).isTrue();
    }

    @SuppressWarnings("unchecked")
    private static AbstractOutWorker<StandardMessage> worker() {
        return mock(AbstractOutWorker.class);
    }

    private static StandardMessage message(String body) {
        var message = new StandardMessage();
        message.body = body;
        message.serial = UUID.randomUUID().toString();
        return message;
    }
}
