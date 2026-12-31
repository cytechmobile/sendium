package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Correlation;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Key;
import gr.cytech.sendium.routing.RoutingFileParser;
import gr.cytech.sendium.routing.StandardOutboundDispatch;
import gr.cytech.sendium.routing.StandardRoutingManager;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class DlrCorrelatorTest {
    private static final Key PROVIDER_KEY = new Key("alpha", "42");
    private static final Instant ACCEPTED_AT = Instant.parse("2026-12-10T12:00:00Z");
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final Clock clock = mock(Clock.class);
    private final MemoryProviderCorrelationMap correlations = new MemoryProviderCorrelationMap(clock);
    private final DlrCorrelator correlator = new DlrCorrelator(correlations, metrics);

    @AfterEach
    void closeMetrics() {
        metrics.close();
    }

    @Test
    void offersOnlyFirstTerminalReceiptForSameProviderKey() throws Exception {
        Correlation correlation = putMapping();
        var accepted = new Queue<StandardMessage>();
        var workerQueue = new Queue<StandardMessage>();
        var worker = spy(correlator);
        worker.setAcceptedQueue(accepted);
        doReturn("dlrcorrelator.correlator").when(worker).getFullName();
        doReturn("correlator").when(worker).getInstanceName();
        doReturn(true).when(worker).acceptsMessages();
        when(worker.enqueue(any(), eq(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)))
                .thenAnswer(call -> workerQueue.enqueue(call.getArgument(0), call.getArgument(1)));
        var routing = new StandardRoutingManager() {
            {
                var rules = RoutingFileParser.parseRoutingTable(
                        List.of("correlator:workKind:equals:raw_provider_dlr"));
                parseNewRoutingTable(rules, List.of(worker));
            }
        };

        accepted.offer(receipt(StandardMessage.DLR_STAT_DELIVRD));
        accepted.offer(receipt(StandardMessage.DLR_STAT_FAILED));
        var rejected = metrics.counter("test.worker.handoff.rejected");
        assertThat(StandardOutboundDispatch.dispatchAccepted(accepted, routing, rejected)).isTrue();
        assertThat(StandardOutboundDispatch.dispatchAccepted(accepted, routing, rejected)).isTrue();
        worker.doMessage(0, workerQueue.poll());
        worker.doMessage(0, workerQueue.poll());

        assertThat(accepted.poll()).isInstanceOfSatisfying(ClientDlr.class, dlr -> {
            assertThat(dlr.type).isEqualTo(StandardMessage.MSG_DLR);
            assertThat(StandardMessage.getType(dlr.type)).isEqualTo(StandardMessage.MSG_TYPE_DLR);
            assertThat(dlr.serial).isEqualTo(correlation.sourceId());
            assertThat(dlr.owner_id).isEqualTo("account");
            assertThat(dlr.systemId).isEqualTo("client-smpp");
            assertThat(dlr.from).isEqualTo("306900000001");
            assertThat(dlr.to).isEqualTo("Sender");
            assertThat(dlr.state).isEqualTo(StandardMessage.DLR_STAT_DELIVRD);
            assertThat(dlr.extrid).isEqualTo("42");
            assertThat(dlr.dlrReturnMetadata).isEqualTo(correlation.returnMetadata());
            assertThat(dlr.tlvs).containsEntry("carrier_1400", "provider-data");
        });
        assertThat(accepted.poll()).isNull();
        assertThat(correlations.find(PROVIDER_KEY)).isEmpty();
        assertThat(count("missing_mapping")).isEqualTo(1);
        assertThat(rejected.count()).isZero();
    }

    @Test
    void failedOfferConsumesMappingAndCountsFailure() {
        putMapping();
        var accepted = spy(new Queue<>(new LinkedBlockingQueue<StandardMessage>(1)));
        doReturn(false).when(accepted).enqueue(any(), eq(Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS));
        var queued = new StandardMessage();
        accepted.offer(queued);
        correlator.setAcceptedQueue(accepted);

        correlator.doMessage(0, receipt(StandardMessage.DLR_STAT_DELIVRD));

        assertThat(correlations.find(PROVIDER_KEY)).isEmpty();
        assertThat(accepted.poll()).isSameAs(queued);
        assertThat(accepted.poll()).isNull();
        assertThat(count("handoff_failed")).isEqualTo(1);
    }

    @Test
    void staleRemovalPreservesReplacementAndOtherProviderMapping() {
        var original = putMapping();
        var observed = correlations.find(PROVIDER_KEY).orElseThrow();
        var other = new Key("beta", PROVIDER_KEY.providerMessageId());
        correlations.put(other, original);
        var replacement = new Correlation("replacement", original.returnMetadata(), ACCEPTED_AT);
        correlations.put(PROVIDER_KEY, replacement);

        correlations.remove(PROVIDER_KEY, observed);
        assertThat(correlations.find(PROVIDER_KEY)).contains(replacement);
        correlations.remove(PROVIDER_KEY, replacement);
        assertThat(correlations.find(PROVIDER_KEY)).isEmpty();
        assertThat(correlations.find(other)).contains(original);
    }

    @Test
    void dropsExpiredMappingWithoutRequeue() {
        Correlation original = putMapping();
        var accepted = new Queue<StandardMessage>();
        correlator.setAcceptedQueue(accepted);
        Instant expiry = ACCEPTED_AT.plus(Duration.ofDays(7));
        when(clock.instant()).thenReturn(expiry.minusSeconds(1));
        assertThat(correlations.find(PROVIDER_KEY)).contains(original);
        when(clock.instant()).thenReturn(expiry);

        correlator.doMessage(0, receipt(StandardMessage.DLR_STAT_DELIVRD));

        assertThat(correlations.find(PROVIDER_KEY)).isEmpty();
        assertThat(accepted.poll()).isNull();
        assertThat(count("missing_mapping")).isEqualTo(1);
    }

    @Test
    void intermediateReceiptLeavesProviderMappingIntact() {
        Correlation original = putMapping();
        var accepted = new Queue<StandardMessage>();
        correlator.setAcceptedQueue(accepted);

        correlator.doMessage(0, receipt(StandardMessage.DLR_STAT_ACCEPTD));

        assertThat(correlations.find(PROVIDER_KEY)).contains(original);
        assertThat(accepted.poll()).isNull();
        assertThat(count("missing_mapping")).isZero();
    }

    private Correlation putMapping() {
        when(clock.instant()).thenReturn(ACCEPTED_AT);
        var metadata = DlrReturnMetadata.smpp("account", "client-smpp", "Sender", "306900000001");
        var correlation = new Correlation(UUID.randomUUID().toString(), metadata, ACCEPTED_AT);
        correlations.put(PROVIDER_KEY, correlation);
        return correlation;
    }

    private static RawProviderDlr receipt(int state) {
        return new RawProviderDlr(PROVIDER_KEY, "smsc", "upstream", "receipt", state, "0",
                Map.of("carrier_1400", "provider-data"));
    }

    private double count(String result) {
        return metrics.get("sendium.dlr.correlator").tag("result", result).counter().count();
    }
}
