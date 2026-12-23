package gr.cytech.sendium.core;

import gr.cytech.sendium.conf.PropertyChangeEvent;
import gr.cytech.sendium.conf.PropertyChangeListener;
import gr.cytech.sendium.conf.SendiumConfigurationProvider;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.queue.QueueProvider;
import gr.cytech.sendium.core.worker.Tracker;
import gr.cytech.sendium.external.WorkerResourceProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.Collection;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkerDequeueBatchTest {
    private final SendiumConfigurationProvider configuration = mock(SendiumConfigurationProvider.class);
    private final Queue<StandardMessage> queue = spy(new Queue<StandardMessage>());
    private final TestWorker worker = new TestWorker(configuration);
    private final List<StandardMessage> items = Stream.generate(StandardMessage::new).limit(5).toList();

    @Test
    void standaloneWorkerTakesUpToTheConfiguredBatchInOneDequeue() throws Exception {
        start("3", true);
        var thread = worker.new Worker(0);

        assertThat(Stream.of(thread.nextMessage(), thread.nextMessage(), thread.nextMessage())).containsExactlyElementsOf(items.subList(0, 3));
        verify(queue).drainTo(any(Collection.class), eq(3));
        assertThat(queue.size()).isEqualTo(2);
    }

    @Test
    void stoppingReturnsUnprocessedPrefetchedItemsToTheWorkerQueue() throws Exception {
        start("3", true);
        var thread = worker.new Worker(0);

        assertThat(thread.nextMessage()).isSameAs(items.getFirst());
        thread.returnPrefetched();

        assertThat(Stream.generate(queue::poll).limit(5)).containsExactly(items.get(3), items.get(4), items.get(1), items.get(2), null);
    }

    @Test
    void embeddedWorkerKeepsSingleItemDequeue() throws Exception {
        start("3", false);

        assertThat(worker.new Worker(0).nextMessage()).isSameAs(items.getFirst());
        verify(queue, never()).drainTo(any(Collection.class), anyInt());
        assertThat(queue.size()).isEqualTo(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "101", "abc", ""})
    void invalidValueAtStartFallsBackToTheWorkerDefault(String configured) throws Exception {
        start(configured, true);

        worker.new Worker(0).nextMessage();
        verify(queue).drainTo(any(Collection.class), eq(TestWorker.DEFAULT_SIZE));
    }

    @Test
    void otherWorkersKeepOneThreadAndSingleItemDequeueByDefault() {
        var defaults = new AbstractOutWorker<StandardMessage>(configuration, new Queue<>(), "plain", "worker") {
            @Override
            public StandardMessage doMessage(int threadIndex, StandardMessage message) {
                return null;
            }

            @Override
            public String getType() {
                return "plain";
            }
        };
        assertThat(defaults._threadCount[1]).isEqualTo("1");
        assertThat(defaults._dequeueBatchSize[1]).isEqualTo("1");
    }

    @Test
    void invalidReloadKeepsTheCurrentValueAndValidReloadApplies() throws Exception {
        var listener = start("3", true);

        reload(listener, "500");
        worker.new Worker(0).nextMessage();
        verify(queue).drainTo(any(Collection.class), eq(3));

        clearInvocations(queue);
        reload(listener, "2");
        worker.new Worker(1).nextMessage();
        verify(queue).drainTo(any(Collection.class), eq(2));
    }

    private PropertyChangeListener start(String configured, boolean standalone) {
        var resources = mock(WorkerResourceProvider.class);
        var provider = mock(QueueProvider.class);
        when(resources.geQueueProvider()).thenReturn(provider);
        when(provider.subscribe(anyString(), anyString(), anyBoolean())).thenReturn(queue);
        when(configuration.getPrpt(worker._dequeueBatchSize)).thenReturn(configured);
        worker.workerResources = resources;
        if (standalone) {
            worker.setAcceptedQueue(new Queue<>());
        }
        worker.init(resources, mock(Tracker.class));
        items.forEach(queue::offer);
        var listener = ArgumentCaptor.forClass(PropertyChangeListener.class);
        verify(configuration).addPropertyChangeListener(listener.capture());
        return listener.getValue();
    }

    private void reload(PropertyChangeListener listener, String value) {
        when(configuration.getPrpt(worker._dequeueBatchSize)).thenReturn(value);
        listener.propertyChange(new PropertyChangeEvent(worker._dequeueBatchSize[0], value));
    }

    private static final class TestWorker extends AbstractOutWorker<StandardMessage> {
        private static final int DEFAULT_SIZE = 4;

        private TestWorker(SendiumConfigurationProvider configuration) {
            super(configuration, new Queue<>(), "batch-test", "worker");
        }

        @Override
        protected int defaultDequeueBatchSize() {
            return DEFAULT_SIZE;
        }

        @Override
        public StandardMessage doMessage(int threadIndex, StandardMessage message) {
            return null;
        }

        @Override
        public String getType() {
            return "batch-test";
        }
    }
}
