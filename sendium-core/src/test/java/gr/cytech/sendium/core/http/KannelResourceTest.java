package gr.cytech.sendium.core.http;

import gr.cytech.sendium.auth.CredentialFileWatcher;
import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.InMemoryQueueProvider;
import gr.cytech.sendium.core.queue.Queue;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class KannelResourceTest {
    @Test
    void attributesMetricsToCredentialRatherThanRequestOwner() {
        var credential = new CredentialFileWatcher.Credential(CredentialFileWatcher.CredentialType.HTTP,
                "trusted-account", null, USERNAME, PASSWORD, null, Set.of());
        when(resource.credentialFileWatcher.getValidCredentials()).thenReturn(Map.of(USERNAME, credential));
        resource.requestContext = mock(jakarta.ws.rs.container.ContainerRequestContext.class);
        assertThat(submit(null).getStatus()).isEqualTo(202);
        verify(resource.requestContext).setProperty(gr.cytech.sendium.core.AccountSubmissionMetrics.HTTP_ACCOUNT, "trusted-account");
    }

    private static final String USERNAME = "http-user";
    private static final String PASSWORD = "secret";

    private Queue<StandardMessage> routerQueue;
    private KannelResource resource;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        InMemoryQueueProvider queueProvider = mock(InMemoryQueueProvider.class);
        routerQueue = mock(Queue.class);
        when(queueProvider.getRouterQueue()).thenReturn(routerQueue);

        CredentialFileWatcher credentials = mock(CredentialFileWatcher.class);
        CredentialFileWatcher.Credential credential = new CredentialFileWatcher.Credential(
                CredentialFileWatcher.CredentialType.HTTP, null, null, USERNAME, PASSWORD, null, Set.of());
        when(credentials.getValidCredentials()).thenReturn(Map.of(USERNAME, credential));

        resource = new KannelResource();
        resource.queueProvider = queueProvider;
        resource.credentialFileWatcher = credentials;
        resource.configurationHandler = mock(SendiumConfigurationHandler.class);
    }

    @Test
    void enqueuesSubmissionWithoutDlrMetadataWhenCallbackIsAbsent() throws InterruptedException {
        ArgumentCaptor<StandardMessage> messageCaptor = ArgumentCaptor.forClass(StandardMessage.class);

        Response response = submit(null);

        verify(routerQueue).enqueue(messageCaptor.capture());
        StandardMessage message = messageCaptor.getValue();
        assertThat(response.getStatus()).isEqualTo(Response.Status.ACCEPTED.getStatusCode());
        assertThat(response.getEntity()).isEqualTo(message.serial);
        assertThat(message.acked).isFalse();
        assertThat(message.dlrReturnMetadata).isNull();
    }

    @Test
    void callbackSubmissionCarriesHttpReturnMetadata() throws InterruptedException {
        ArgumentCaptor<StandardMessage> messageCaptor = ArgumentCaptor.forClass(StandardMessage.class);

        Response response = submit("https://callback.test/dlr");

        assertThat(response.getStatus()).isEqualTo(Response.Status.ACCEPTED.getStatusCode());
        verify(routerQueue).enqueue(messageCaptor.capture());
        StandardMessage message = messageCaptor.getValue();
        assertThat(message.acked).isTrue();
        assertThat(message.dlrReturnMetadata.channel()).isEqualTo(DlrReturnMetadata.DeliveryChannel.HTTP);
        assertThat(message.dlrReturnMetadata.accountId()).isEqualTo(USERNAME);
        assertThat(message.dlrReturnMetadata.sourceAddress()).isEqualTo("Sender");
        assertThat(message.dlrReturnMetadata.destinationAddress()).isEqualTo("306910000000");
        assertThat(message.dlrReturnMetadata.forwardDlrUrl()).isEqualTo("https://callback.test/dlr");
    }

    @Test
    void returnsRetryableFailureWhenQueueAdmissionIsInterrupted() throws InterruptedException {
        doThrow(new InterruptedException("interrupted"))
                .when(routerQueue).enqueue(any(StandardMessage.class));

        try {
            Response response = submit(null);

            assertThat(response.getStatus()).isEqualTo(Response.Status.SERVICE_UNAVAILABLE.getStatusCode());
            assertThat(response.getEntity()).isEqualTo("Temporal failure, try again later.");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void logsKannelAuthenticationRejectionsWithoutEchoingCredentials() {
        var records = new ArrayList<LogRecord>();
        Logger logger = Logger.getLogger(KannelResource.class.getName());
        Level previousLevel = logger.getLevel();
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        String apiKey = "native-only-key";
        var credential = new CredentialFileWatcher.Credential(CredentialFileWatcher.CredentialType.HTTP,
                "account", null, null, null, apiKey, Set.of());
        when(resource.credentialFileWatcher.getValidCredentials()).thenReturn(Map.of(apiKey, credential));

        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            assertThatThrownBy(() -> resource.validateKannelAuth("unknown-user", PASSWORD))
                    .isInstanceOf(WebApplicationException.class);
            assertThatThrownBy(() -> resource.validateKannelAuth(apiKey, PASSWORD))
                    .isInstanceOf(WebApplicationException.class);
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
        }

        assertThat(records).extracting(LogRecord::getMessage).containsExactly(
                "authenticateKannel|error|reason:unknownCredential", "authenticateKannel|error|reason:invalidPassword");
        assertThat(records).allSatisfy(record -> assertThat(record.getLevel().intValue()).isEqualTo(Level.WARNING.intValue()));
    }

    private Response submit(String dlrUrl) {
        return submit(dlrUrl, dlrUrl == null ? null : 3);
    }

    private Response submit(String dlrUrl, Integer mask) {
        return submitWithMask(dlrUrl, mask == null ? null : mask.toString());
    }

    private Response submitWithMask(String dlrUrl, String mask) {
        return resource.receiveSms(
                USERNAME, PASSWORD, "Sender", "306910000000", "Hello", null, null, null,
                null, null, null, null, dlrUrl, null, null, null, null, null, null, null, null,
                mask);
    }

    @Test
    void omittedAndZeroMaskDisableReceiptsEvenWithCallbackUrl() throws InterruptedException {
        var messageCaptor = ArgumentCaptor.forClass(StandardMessage.class);
        for (Integer mask : new Integer[]{null, 0}) {
            assertThat(submit("https://callback.test/dlr", mask).getStatus()).isEqualTo(202);
        }
        verify(routerQueue, org.mockito.Mockito.times(2)).enqueue(messageCaptor.capture());
        assertThat(messageCaptor.getAllValues()).allSatisfy(message -> {
            assertThat(message.acked).isFalse();
            assertThat(message.dlrReturnMetadata).isNull();
        });
    }

    @Test
    void rejectsUnsupportedMasksAndMissingCallbackBeforeAdmission() {
        for (int mask : new int[]{-1, 4, 8, 16, 31}) {
            assertThat(submit("https://callback.test/dlr", mask).getStatus()).isEqualTo(400);
        }
        assertThat(submit(null, 1).getStatus()).isEqualTo(400);
        for (String mask : new String[]{"", "abc", "1.5", "2147483648"}) {
            assertThat(submitWithMask("https://callback.test/dlr", mask).getStatus()).isEqualTo(400);
        }
        verifyNoInteractions(routerQueue);
    }

    @Test
    void supportedMasksRemainInAdmissionMetadata() throws InterruptedException {
        var messageCaptor = ArgumentCaptor.forClass(StandardMessage.class);
        for (int mask : new int[]{1, 2, 3}) {
            assertThat(submit("https://callback.test/dlr", mask).getStatus()).isEqualTo(202);
        }
        verify(routerQueue, org.mockito.Mockito.times(3)).enqueue(messageCaptor.capture());
        assertThat(messageCaptor.getAllValues()).extracting(message -> message.dlrReturnMetadata.dlrMask())
                .containsExactly(1, 2, 3);
    }

    @Test
    @SuppressWarnings("unchecked")
    void acceptedQueueOwnsSuccessfulSubmissionAndRejectsWhenFull() {
        var accepted = new Queue<>(new ArrayBlockingQueue<StandardMessage>(1));
        Instance<Queue<StandardMessage>> queues = mock(Instance.class);
        when(queues.get()).thenReturn(accepted);
        resource.bindAcceptedQueue(queues);
        Response response = submit("https://callback.test/dlr");
        assertThat(response.getStatus()).isEqualTo(202);
        assertThat(submit(null).getStatus()).isEqualTo(503);
        var retained = accepted.poll();
        assertThat(retained).isNotNull();
        assertThat(retained.serial).isEqualTo(response.getEntity());
        assertThat(retained.body).isEqualTo("Hello");
        assertThat(retained.dlrReturnMetadata.channel()).isEqualTo(DlrReturnMetadata.DeliveryChannel.HTTP);
        verifyNoInteractions(routerQueue);
    }
}
