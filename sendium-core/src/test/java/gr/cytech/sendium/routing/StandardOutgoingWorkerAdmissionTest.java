package gr.cytech.sendium.routing;

import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.InMemoryQueueProvider;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.smpp.server.SmppServerWorker;
import gr.cytech.sendium.external.WorkerResourceProvider;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Annotation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StandardOutgoingWorkerAdmissionTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("unchecked")
    void acceptedQueueIsOptionalAndBoundBeforeStartup(boolean usingAccepted) {
        var handler = new StandardOutgoingWorkerHandler();
        handler.availableWorkers = mock(Instance.class);
        Instance<AbstractOutWorker<StandardMessage>> selected = mock(Instance.class);
        SmppServerWorker<StandardMessage> worker = mock(SmppServerWorker.class);
        when(handler.availableWorkers.select(any(Annotation[].class))).thenReturn(selected);
        when(selected.get()).thenReturn(worker);
        when(worker.getType()).thenReturn(SmppServerWorker.TYPE_SMPP_SERVER);
        when(worker.isKeepOnRunning()).thenReturn(true);
        handler.configurationHandler = mock(SendiumConfigurationHandler.class);
        handler.queueProvider = mock(InMemoryQueueProvider.class);
        when(handler.queueProvider.getRouterQueue()).thenReturn(new Queue<>());
        handler.workerResourceProvider = mock(WorkerResourceProvider.class);
        handler.routingManager = mock(StandardRoutingManager.class);

        Instance<Queue<StandardMessage>> acceptedQueues = mock(Instance.class);
        var accepted = new Queue<StandardMessage>();
        when(acceptedQueues.isUnsatisfied()).thenReturn(!usingAccepted);
        when(acceptedQueues.get()).thenReturn(accepted);
        handler.bindAcceptedQueue(acceptedQueues);

        assertThat(handler.startWorker("server", SmppServerWorker.TYPE_SMPP_SERVER)).isSameAs(worker);

        if (usingAccepted) {
            var order = inOrder(worker);
            order.verify(worker).setAcceptedQueue(accepted);
            order.verify(worker).start();
        } else {
            verify(worker, never()).setAcceptedQueue(any());
            verify(worker).start();
        }
    }
}
