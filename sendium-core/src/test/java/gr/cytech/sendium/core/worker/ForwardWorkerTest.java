package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.conf.SendiumConfigurationProvider;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.smpp.server.SmppServerWorker;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ForwardWorkerTest {
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final OutgoingWorkerManager workers = mock(OutgoingWorkerManager.class);
    private final HttpClient http = mock(HttpClient.class);
    private final ForwardWorker forwarder = new ForwardWorker(workers, metrics, new ForwardMoService(), http);
    private final Queue<StandardMessage> accepted = new Queue<>();

    @AfterEach
    void closeMetrics() {
        metrics.close();
    }

    @Test
    void reoffersHttpReceiptUntilTenthAttempt() throws Exception {
        var receipt = receipt(DlrReturnMetadata.http("account", "from", "to", "https://example.test/?id=%I"));
        verifyRetryLimitOnServiceUnavailable(receipt);
        verify(http, times(10)).send(any(HttpRequest.class), any());
    }

    private void serviceUnavailable() throws Exception {
        @SuppressWarnings("unchecked")
        HttpResponse<Void> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(503);
        when(http.<Void>send(any(), any())).thenReturn(response);
    }

    @ParameterizedTest(name = "{0} retry: queue {1}")
    @CsvSource({"dlr, refuses", "dlr, throws", "mo, refuses", "mo, throws"})
    void failedRetryAdmissionCountsOnlyTheDroppedWork(String kind, String failure) throws Exception {
        ForwardWork work = kind.equals("dlr")
                ? receipt(DlrReturnMetadata.http("account", "from", "to", "https://example.test/?id=%I"))
                : mo("https://example.test/mo");
        var queue = new Queue<StandardMessage>() {
            int attempts;

            @Override
            public boolean enqueue(StandardMessage message, long timeoutMillis) {
                attempts++;
                assertThat(message).isSameAs(work);
                if (failure.equals("throws")) {
                    throw new IllegalStateException("admission unavailable");
                }
                return false;
            }
        };
        forwarder.setAcceptedQueue(queue);
        serviceUnavailable();

        forwarder.doMessage(0, work);

        verify(http).send(any(HttpRequest.class), any());
        assertThat(queue.attempts).isOne();
        assertThat(queue.isEmpty()).isTrue();
        for (String type : List.of("dlr", "mo")) {
            assertThat(metrics.get("sendium." + type + ".forward.dropped")
                    .tag("reason", "accepted_offer_failed").counter().count())
                    .as("%s drops", type).isEqualTo(type.equals(kind) ? 1 : 0);
        }
    }

    private void verifyRetryLimitOnServiceUnavailable(ForwardWork work) throws Exception {
        forwarder.setAcceptedQueue(accepted);
        serviceUnavailable();

        for (int attempt = 1; attempt <= 10; attempt++) {
            forwarder.doMessage(0, work);
            assertThat(work.forwardingAttempts()).isEqualTo(attempt);
            if (attempt < 10) {
                assertThat(accepted.poll()).isSameAs(work);
            }
        }

        assertThat(accepted.poll()).isNull();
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
        var logger = Logger.getLogger(ForwardWorker.class.getName());
        var previousLevel = logger.getLevel();
        logger.setLevel(Level.WARNING);
        logger.addHandler(collector);
        try {
            forwarder.doMessage(0, receipt);
        } finally {
            logger.removeHandler(collector);
            logger.setLevel(previousLevel);
        }
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.getMessage()).isEqualTo("forwardCallback|error|sourceId:" + receipt.serial + "|reason:invalidUri");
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

    @Test
    void reoffersHttpMoUntilTenthAttempt() throws Exception {
        verifyRetryLimitOnServiceUnavailable(mo("https://example.test/mo"));
        verify(http, times(10)).send(org.mockito.ArgumentMatchers.argThat(request -> request.method().equals("POST")), any());
    }

    @Test
    void dropsMoWithoutHttpCallback() {
        forwarder.setAcceptedQueue(accepted);

        forwarder.doMessage(0, mo(null));

        assertThat(accepted.poll()).isNull();
        verifyNoInteractions(workers, http);
        assertThat(metrics.get("sendium.mo.forward.dropped").tag("reason", "missing_callback").counter().count())
                .isEqualTo(1);
    }

    @Test
    void configuredAttemptLimitOfOneDoesNotReofferHttpFailures() throws Exception {
        configureAttemptLimit("1");
        forwarder.setAcceptedQueue(accepted);
        @SuppressWarnings("unchecked")
        HttpResponse<Void> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(503);
        when(http.<Void>send(any(), any())).thenReturn(response);
        var mo = mo("https://example.test/mo");

        forwarder.doMessage(0, mo);

        verify(http).send(any(HttpRequest.class), any());
        assertThat(mo.forwardingAttempts).isEqualTo(1);
        assertThat(accepted.poll()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "invalid"})
    void rejectsInvalidAttemptLimit(String value) {
        assertThatThrownBy(() -> configureAttemptLimit(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outSms.instance.moforwarder.http.max-attempts", "expectedPositiveInteger");
    }

    private void configureAttemptLimit(String value) {
        var configuration = mock(SendiumConfigurationProvider.class);
        when(configuration.getPrpt(any(String[].class))).thenAnswer(call -> call.<String[]>getArgument(0)[1]);
        when(configuration.getPrpt("outSms.instance.moforwarder.http.max-attempts", "10")).thenReturn(value);
        forwarder.setupInstance(configuration, "moforwarder", new Queue<>());
    }

    private static ClientMo mo(String callback) {
        var mo = new ClientMo(callback, ForwardMoService.ForwardFormat.JSON);
        mo.from = "1234";
        mo.to = "5678";
        mo.body = "mobile originated";
        return mo;
    }

    private static ClientDlr receipt(DlrReturnMetadata metadata) {
        var raw = new RawProviderDlr(new ProviderCorrelationMap.Key("carrier", "id"), "to", "from", "receipt-body",
                StandardMessage.DLR_STAT_DELIVRD, "000", null);
        return new ClientDlr(raw, new ProviderCorrelationMap.Correlation("gateway-id", metadata, Instant.now()));
    }
}
