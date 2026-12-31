package gr.cytech.sendium.routing;

import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.MessageQueue;
import gr.cytech.sendium.core.queue.Queue;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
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
        when(provider.enqueue(any(), eq(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)))
                .thenAnswer(call -> workerQueue.enqueue(call.getArgument(0), call.getArgument(1)));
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
    void workerOfferRejectionIsCountedAndDoesNotStallDispatch() throws Exception {
        var accepted = new Queue<StandardMessage>();
        var provider = worker();
        var routing = mock(StandardRoutingManager.class);
        when(routing.lookupForLifecycle(any())).thenReturn(new RoutingLookupResult(List.of(provider), true));
        var first = message("rejected");
        var second = message("offered");
        when(provider.enqueue(same(first), eq(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS))).thenReturn(false);
        when(provider.enqueue(same(second), eq(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS))).thenReturn(true);
        accepted.offer(first);
        accepted.offer(second);

        var rejected = metrics.counter("rejected");
        assertThat(StandardOutboundDispatch.dispatchAccepted(accepted, routing, rejected)).isTrue();
        assertThat(StandardOutboundDispatch.dispatchAccepted(accepted, routing, rejected)).isTrue();
        verify(provider).enqueue(same(first), eq(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS));
        verify(provider).enqueue(same(second), eq(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS));
        assertThat(accepted.isEmpty()).isTrue();
        assertThat(rejected.count()).isEqualTo(1);
    }

    @Test
    void workerExceptionCountsOneRejectionAndDispatchesRestOfBatch() throws Exception {
        var accepted = new Queue<StandardMessage>();
        var workerQueue = new Queue<StandardMessage>();
        var provider = worker();
        var routing = mock(StandardRoutingManager.class);
        when(routing.lookupForLifecycle(any())).thenReturn(new RoutingLookupResult(List.of(provider), true));
        var first = message("failed");
        var second = message("offered");
        when(provider.enqueue(same(first), eq(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)))
                .thenThrow(new IllegalStateException("worker unavailable"));
        when(provider.enqueue(same(second), eq(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)))
                .thenAnswer(call -> workerQueue.enqueue(call.getArgument(0), call.getArgument(1)));
        accepted.offer(first);
        accepted.offer(second);

        var rejected = metrics.counter("rejected");
        assertThat(StandardOutboundDispatch.dispatchAcceptedBatch(accepted, routing, rejected, 2)).isEqualTo(2);
        verify(provider).enqueue(same(first), eq(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS));
        verify(provider).enqueue(same(second), eq(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS));
        assertThat(accepted.isEmpty()).isTrue();
        assertThat(workerQueue.poll()).isSameAs(second);
        assertThat(workerQueue.poll()).isNull();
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

    @Test
    @SuppressWarnings("unchecked")
    void dispatchAcceptsAMessageQueueThatDoesNotExtendQueue() throws Exception {
        var accepted = (MessageQueue<StandardMessage>) mock(MessageQueue.class);
        var routing = mock(StandardRoutingManager.class);
        var message = message("no route");
        when(accepted.poll()).thenReturn(message);
        when(accepted.enqueue(message, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)).thenReturn(true);
        when(routing.lookupForLifecycle(message)).thenReturn(RoutingLookupResult.EMPTY_RESULT);

        assertThat(StandardOutboundDispatch.dispatchAcceptedBatch(accepted, routing, metrics.counter("rejected"), 1)).isZero();
        verify(accepted).enqueue(message, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS);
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
        verify(provider, never()).enqueue(any(), eq(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS));
        assertThat(rejected.count()).isZero();

        routing.parseNewRoutingTable(RoutingFileParser.parseRoutingTable(List.of("provider::default:")), List.of(provider));
        when(provider.enqueue(message, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)).thenReturn(true);
        assertThat(StandardOutboundDispatch.dispatchAccepted(accepted, routing, rejected)).isTrue();
        verify(provider).enqueue(message, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS);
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
