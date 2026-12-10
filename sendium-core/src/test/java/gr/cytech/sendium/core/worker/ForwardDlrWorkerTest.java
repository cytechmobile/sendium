package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.smpp.server.SmppServerWorker;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ForwardDlrWorkerTest {
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final OutgoingWorkerManager workers = mock(OutgoingWorkerManager.class);
    private final HttpClient http = mock(HttpClient.class);
    private final ForwardDlrWorker forwarder = new ForwardDlrWorker(workers, metrics, http);
    private final Queue<StandardMessage> accepted = new Queue<>();

    @AfterEach
    void closeMetrics() {
        metrics.close();
    }

    @Test
    void reoffersHttpReceiptUntilTenthAttempt() throws Exception {
        forwarder.setAcceptedQueue(accepted);
        var receipt = receipt(DlrReturnMetadata.http("account", "from", "to", "https://example.test/?id=%I"));
        @SuppressWarnings("unchecked")
        HttpResponse<Void> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(503);
        when(http.<Void>send(any(), any())).thenReturn(response);

        for (int attempt = 1; attempt <= 10; attempt++) {
            forwarder.doMessage(0, receipt);
            assertThat(receipt.forwardingAttempts).isEqualTo(attempt);
            if (attempt < 10) {
                assertThat(accepted.poll()).isSameAs(receipt);
            }
        }

        assertThat(accepted.poll()).isNull();
        verify(http, times(10)).send(any(HttpRequest.class), any());
    }

    @Test
    void doesNotReplayReceiptWhenClientBindsAfterDrop() {
        forwarder.setAcceptedQueue(accepted);
        var receipt = receipt(DlrReturnMetadata.smpp("account", "client", "from", "to"));
        @SuppressWarnings("unchecked")
        SmppServerWorker<StandardMessage> server = mock(SmppServerWorker.class);
        when(workers.getWorkersCopy()).thenReturn(List.of(server));
        when(server.forwardAcceptedDlr(receipt)).thenReturn(false, true);

        forwarder.doMessage(0, receipt);

        verify(server).forwardAcceptedDlr(receipt);
        assertThat(accepted.poll()).isNull();
        assertThat(metrics.get("sendium.dlr.forward.dropped").tag("reason", "smpp_unbound").counter().count())
                .isEqualTo(1);
    }

    @Test
    void failureLogOmitsPayloadAndCallbackCredentials() throws Exception {
        forwarder.setAcceptedQueue(accepted);
        var receipt = receipt(DlrReturnMetadata.http("account", "from", "to", "https://example.test/[callback-secret]"));
        var events = new ArrayList<LogRecord>();
        Handler collector = new Handler() {
            @Override
            public void publish(LogRecord record) {
                events.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        var logger = Logger.getLogger(ForwardDlrWorker.class.getName());
        logger.addHandler(collector);
        try {
            forwarder.doMessage(0, receipt);
        } finally {
            logger.removeHandler(collector);
        }
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.getMessage()).contains("invalidUri").doesNotContain("callback-secret", "receipt-body");
            assertThat(event.getParameters()).containsExactly(receipt.serial);
            assertThat(event.getThrown()).isNull();
        });
        verify(http, never()).send(any(HttpRequest.class), any());
        assertThat(accepted.poll()).isNull();
    }

    @Test
    void providerRejectionUsesKannelSubmissionFailureMaskAndEvent() throws Exception {
        var original = new StandardMessage();
        original.serial = "gateway-id";
        original.dlrReturnMetadata = DlrReturnMetadata.http("account", "from", "to", "https://example.test/?type=%d", 16);
        @SuppressWarnings("unchecked")
        HttpResponse<Void> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(http.<Void>send(any(), any())).thenReturn(response);

        forwarder.doMessage(0, ClientDlr.providerRejection(original, null, "22"));

        verify(http).send(org.mockito.ArgumentMatchers.argThat(request -> request.uri().getQuery().equals("type=16")), any());
    }

    private static ClientDlr receipt(DlrReturnMetadata metadata) {
        var raw = new RawProviderDlr(new ProviderCorrelationMap.Key("carrier", "id"), "to", "from", "receipt-body",
                StandardMessage.DLR_STAT_DELIVRD, "000", null);
        return new ClientDlr(raw, new ProviderCorrelationMap.Correlation("gateway-id", metadata, Instant.now()));
    }
}
