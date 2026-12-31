package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.conf.SendiumConfigurationProvider;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.dlr.DlrService;
import gr.cytech.sendium.core.dlr.DlrStorageException;
import gr.cytech.sendium.core.dlr.MessageState;
import gr.cytech.sendium.core.dlr.ProviderDlrEvent;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.external.WorkerResourceProvider;
import gr.cytech.sendium.util.MessageTrace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StandardMessageTrackerTest {

    @Mock
    private AbstractOutWorker<StandardMessage> outWorker;

    @Mock
    private WorkerResourceProvider workerResources;

    @Mock
    private DlrService dlrService;

    private StandardMessageTracker tracker;

    @BeforeEach
    void setUp() {
        when(outWorker.getWorkerResources()).thenReturn(workerResources);
        when(workerResources.isDlrPersistenceEnabled()).thenReturn(true);
        when(workerResources.getDlrService()).thenReturn(dlrService);
        when(outWorker.getType()).thenReturn("testWorker");
        when(outWorker.getDlrProviderName()).thenReturn("provider-1");
        when(dlrService.recordProviderAcceptedAsync(any(), any(), any()))
                .thenReturn(CompletableFuture.completedFuture(Optional.empty()));

        tracker = new StandardMessageTracker(outWorker);
    }

    @Test
    void updateSendStatusAndExtID_WithValidIds_Returns1() {
        StandardMessage pMsg = new StandardMessage();
        pMsg.serial = "gw-123";
        pMsg.reassembledParts = new ArrayList<>(List.of("part-1", "part-2"));
        pMsg.dlrReturnMetadata = DlrReturnMetadata.smpp(
                "accountId", "systemId", "from", "to");

        int result = tracker.updateSendStatusAndExtID("gw-123", pMsg, "provider-message-456");

        assertEquals(1, result);
        ArgumentCaptor<MessageState> captor = ArgumentCaptor.forClass(MessageState.class);
        verify(dlrService).recordProviderAcceptedAsync(
                captor.capture(), eq("provider-1"), eq("provider-message-456"));
        assertEquals("gw-123", captor.getValue().getGatewayMsgId());
        assertEquals("accountId", captor.getValue().getAccountId());
        assertEquals("systemId", captor.getValue().getSystemId());
        assertEquals(MessageState.DeliveryChannel.SMPP, captor.getValue().getDeliveryChannel());
        assertEquals(List.of("part-1", "part-2"), captor.getValue().getReassembledParts());
    }

    @Test
    void providerHandoffWaitsForBatchCommit() {
        var commit = new CompletableFuture<Optional<MessageState>>();
        when(dlrService.recordProviderAcceptedAsync(any(), eq("provider-1"), eq("provider-message"))).thenReturn(commit);
        var message = new StandardMessage();
        message.serial = UUID.randomUUID().toString();
        message.dlrReturnMetadata = DlrReturnMetadata.http("account", "from", "to", "https://example.test/dlr");

        var completion = tracker.handoffProviderAccepted("hash", message, "provider-message").toCompletableFuture();
        assertFalse(completion.isDone());
        commit.complete(Optional.empty());
        completion.join();
        verify(dlrService, never()).recordProviderAccepted(any(), any(), any());
    }

    @Test
    void coordinatedProviderHandoffReportsBatchPersistenceFailure() {
        var message = new StandardMessage();
        message.serial = "gw-123";
        message.dlrReturnMetadata = DlrReturnMetadata.smpp("account", "system", "from", "to");
        var failure = new DlrStorageException("batch persistence failed");
        when(dlrService.recordProviderAcceptedAsync(any(), any(), any())).thenReturn(CompletableFuture.failedFuture(failure));

        var completion = tracker.handoffProviderAccepted("hash", message, "provider-message").toCompletableFuture();

        assertSame(failure, assertThrows(CompletionException.class, completion::join).getCause());
    }

    @Test
    void nativeCallbackFormatSurvivesTrackingAndProviderEventSnapshot() {
        var message = new StandardMessage();
        message.serial = UUID.randomUUID().toString();
        message.dlrReturnMetadata = DlrReturnMetadata.httpJson("account", "from", "to", "https://example.test/callback");

        tracker.handoffProviderAccepted("hash", message, "provider-id").toCompletableFuture().join();

        var state = ArgumentCaptor.forClass(MessageState.class);
        verify(dlrService).recordProviderAcceptedAsync(state.capture(), eq("provider-1"), eq("provider-id"));
        var event = new ProviderDlrEvent.Accepted(state.getValue(), "provider-1", "provider-id");
        state.getValue().setHttpCallbackFormat(DlrReturnMetadata.HttpCallbackFormat.KANNEL_GET);
        assertEquals(DlrReturnMetadata.HttpCallbackFormat.JSON_POST, event.message().getHttpCallbackFormat());
        assertEquals("account", event.message().getAccountId());
    }

    @Test
    void updateSendStatusAndExtID_WithNullGatewayMessageId_Returns0() {
        StandardMessage pMsg = new StandardMessage();
        pMsg.serial = null;

        int result = tracker.updateSendStatusAndExtID(null, pMsg, "provider-message-456");

        assertEquals(0, result);
        verify(dlrService, never()).recordProviderAcceptedAsync(any(), any(), any());
    }

    @Test
    void updateSendStatusAndExtID_WithNullProviderMessageId_Returns0() {
        StandardMessage pMsg = new StandardMessage();
        pMsg.serial = "gw-123";

        int result = tracker.updateSendStatusAndExtID("gw-123", pMsg, null);

        assertEquals(0, result);
        verify(dlrService, never()).recordProviderAcceptedAsync(any(), any(), any());
    }

    @Test
    void updateSendStatusAndExtID_WhenAsyncStorageFails_DoesNotResendAcceptedSms() throws InterruptedException {
        StandardMessage pMsg = new StandardMessage();
        pMsg.serial = "gw-123";
        pMsg.dlrReturnMetadata = DlrReturnMetadata.smpp(
                "accountId", "systemId", "from", "to");
        when(dlrService.recordProviderAcceptedAsync(any(MessageState.class), eq("provider-1"), eq("provider-message-456")))
                .thenReturn(CompletableFuture.failedFuture(new DlrStorageException("Failed to link provider DLR ID")));

        assertEquals(1, tracker.updateSendStatusAndExtID("gw-123", pMsg, "provider-message-456"));
        verify(dlrService).recordProviderAcceptedAsync(
                any(MessageState.class), eq("provider-1"), eq("provider-message-456"));
        verify(outWorker, never()).enqueueToRouter(any());
    }

    @Test
    void updateSendStatusAndExtID_WhenPersistenceDisabled_SkipsLinking() {
        when(workerResources.isDlrPersistenceEnabled()).thenReturn(false);
        StandardMessage pMsg = new StandardMessage();
        pMsg.serial = "gw-123";

        int result = tracker.updateSendStatusAndExtID("gw-123", pMsg, "provider-message-456");

        assertEquals(0, result);
        verify(workerResources, never()).getDlrService();
    }

    @Test
    void updateSendStatusAndExtID_WithoutReturnMetadata_SkipsPersistence() {
        StandardMessage pMsg = new StandardMessage();
        pMsg.serial = "gw-123";

        int result = tracker.updateSendStatusAndExtID("gw-123", pMsg, "provider-message-456");

        assertEquals(0, result);
        verify(dlrService, never()).recordProviderAcceptedAsync(any(), any(), any());
    }

    @Test
    void submissionFailure_PersistsAndEnqueuesSmppDlr() throws InterruptedException {
        StandardMessage message = new StandardMessage();
        message.serial = "gw-123";
        message.dlrReturnMetadata = DlrReturnMetadata.smpp(
                "accountId", "systemId", "from", "to");
        MessageState rejected = new MessageState(
                "gw-123", "accountId", "systemId", "from", "to", null);
        rejected.setDeliveryChannel(MessageState.DeliveryChannel.SMPP);
        when(dlrService.recordProviderRejectedAsync(any(), eq("provider-1"), eq("provider-message-456"),
                eq(StandardMessage.DLR_STAT_FAILED), eq("22")))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(rejected)));

        tracker.createAndEnqueueSubmissionFailure(message, "provider-message-456", "hash",
                "5", StandardMessage.DLR_STAT_FAILED, "22", null);

        ArgumentCaptor<StandardMessage> captor = ArgumentCaptor.forClass(StandardMessage.class);
        verify(outWorker).enqueueToRouter(captor.capture());
        assertEquals(StandardMessage.MSG_DLR, captor.getValue().type);
        assertEquals("gw-123", captor.getValue().serial);
        assertEquals("5", captor.getValue().body);
        assertEquals("22", captor.getValue().errcode);
    }

    @Test
    void processedReceiptLogRespectsTraceModeAndOmitsThePayload() throws InterruptedException {
        var configuration = mock(SendiumConfigurationProvider.class);
        when(configuration.getPrpt(MessageTrace.TRACE_MODE)).thenReturn("off", "necessary");
        when(outWorker.getConfigurationProvider()).thenReturn(configuration);
        int deliveryStatus = StandardMessage.DLR_STAT_DELIVRD;
        var state = new MessageState("gateway-id", "account", "system", "from", "to", null);
        state.setDeliveryChannel(MessageState.DeliveryChannel.SMPP);
        when(dlrService.resolveDlr("provider-1", "provider-id", deliveryStatus, "000")).thenReturn(Optional.of(state));

        var records = new ArrayList<LogRecord>();
        Logger logger = Logger.getLogger(StandardMessageTracker.class.getName());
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
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            tracker.createAndEnqueueDLR(0, "provider-id", "hash", "from", "to", "private-receipt", deliveryStatus, "000", null);
            assertTrue(records.isEmpty());
            tracker.createAndEnqueueDLR(0, "provider-id", "hash", "from", "to", "private-receipt", deliveryStatus, "000", null);
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
        }

        assertEquals(1, records.size());
        String text = records.getFirst().getMessage();
        assertTrue(text.startsWith("receiveDlr|processed|deliveryStatus:" + deliveryStatus + "|providerMessageId:provider-id|serial:gateway-id|"));
        assertFalse(text.contains("private-receipt"));
        verify(outWorker, times(2)).enqueueToRouter(any());
    }

    @Test
    void coordinatedSubmissionFailureDoesNotTreatInterruptedDlrHandoffAsSuccess() throws InterruptedException {
        var message = new StandardMessage();
        message.serial = "gw-123";
        message.dlrReturnMetadata = DlrReturnMetadata.smpp("account", "system", "from", "to");
        var rejected = new MessageState("gw-123", "account", "system", "from", "to", null);
        rejected.setDeliveryChannel(MessageState.DeliveryChannel.SMPP);
        when(dlrService.recordProviderRejectedAsync(any(), any(), any(), anyInt(), any()))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(rejected)));
        doThrow(new InterruptedException("interrupted")).when(outWorker).enqueueToRouter(any());
        try {
            var completion = tracker.handoffSubmissionFailure(
                    message, "provider", "hash", "5", StandardMessage.DLR_STAT_FAILED, "22").toCompletableFuture();
            assertInstanceOf(DlrStorageException.class, assertThrows(CompletionException.class, completion::join).getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void coordinatedSubmissionFailureWaitsForBatchCommitAndRoutesOnce() throws InterruptedException {
        var message = new StandardMessage();
        message.serial = "gw-123";
        message.dlrReturnMetadata = DlrReturnMetadata.smpp("account", "system", "from", "to");
        var commit = new CompletableFuture<Optional<MessageState>>();
        when(dlrService.recordProviderRejectedAsync(any(), any(), any(), anyInt(), any())).thenReturn(commit);
        var completion = tracker.handoffSubmissionFailure(
                message, "provider", "hash", "5", StandardMessage.DLR_STAT_FAILED, "22").toCompletableFuture();
        assertFalse(completion.isDone());
        verify(outWorker, never()).enqueueToRouter(any());

        var rejected = new MessageState("gw-123", "account", "system", "from", "to", null);
        rejected.setDeliveryChannel(MessageState.DeliveryChannel.SMPP);
        commit.complete(Optional.of(rejected));

        completion.join();
        verify(outWorker).enqueueToRouter(any());
        verify(dlrService, never()).recordProviderRejected(any(), any(), any(), anyInt(), any());
    }

    @Test
    void submissionFailure_PersistsHttpDlrWithoutRouterEnqueue() throws InterruptedException {
        StandardMessage message = new StandardMessage();
        message.serial = "gw-http";
        message.dlrReturnMetadata = DlrReturnMetadata.http(
                "accountId", "from", "to", "https://example.test/dlr");
        MessageState rejected = new MessageState(
                "gw-http", "accountId", "accountId", "from", "to", "https://example.test/dlr");
        rejected.setDeliveryChannel(MessageState.DeliveryChannel.HTTP);
        when(dlrService.recordProviderRejectedAsync(any(), eq("provider-1"), isNull(),
                eq(StandardMessage.DLR_STAT_FAILED), eq("22")))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(rejected)));

        tracker.createAndEnqueueSubmissionFailure(message, null, "",
                "5", StandardMessage.DLR_STAT_FAILED, "22", null);

        var captor = ArgumentCaptor.forClass(MessageState.class);
        verify(dlrService).recordProviderRejectedAsync(captor.capture(), eq("provider-1"), isNull(),
                eq(StandardMessage.DLR_STAT_FAILED), eq("22"));
        var request = captor.getValue();
        assertEquals("gw-http", request.getGatewayMsgId());
        assertEquals("accountId", request.getAccountId());
        assertEquals(MessageState.DeliveryChannel.HTTP, request.getDeliveryChannel());
        assertEquals("https://example.test/dlr", request.getForwardDlrUrl());
        verify(outWorker, never()).enqueueToRouter(any());
    }

    @Test
    void createAndEnqueueDLR_WhenStorageFails_PropagatesToProtocolBoundary() throws InterruptedException {
        when(dlrService.resolveDlr("provider-1", "provider-message-456", 0, "0"))
                .thenThrow(new DlrStorageException("Failed to resolve DLR state"));

        assertThrows(DlrStorageException.class, () -> tracker.createAndEnqueueDLR(
                1, "provider-message-456", "gw-123", "from", "to", "test body", 0, "0", new HashMap<>()));

        verify(outWorker, never()).enqueueToRouter(any());
    }

    @Test
    void asynchronousReceiptDoesNotRouteBeforeCommittedStateIsAvailable() throws InterruptedException {
        var commit = new CompletableFuture<Optional<MessageState>>();
        when(dlrService.resolveDlrAsync("provider-1", "provider-message", 0, "000")).thenReturn(commit);
        var pending = tracker.createAndEnqueueDlrAsync(0, "provider-message", "hash",
                "source", "destination", "receipt", 0, "000", null).toCompletableFuture();
        verify(outWorker, never()).enqueueToRouter(any());
        assertFalse(pending.isDone());

        var state = new MessageState("gw-123", "account", "system", "source", "destination", null);
        state.setDeliveryChannel(MessageState.DeliveryChannel.SMPP);
        commit.complete(Optional.of(state));
        pending.join();
        verify(outWorker).enqueueToRouter(any());
    }

    @Test
    void createAndEnqueueDLR_WhenPersistenceDisabled_DoesNotResolve() throws InterruptedException {
        when(workerResources.isDlrPersistenceEnabled()).thenReturn(false);

        tracker.createAndEnqueueDLR(
                1, "provider-message-456", "gw-123", "from", "to", "test body", 0, "0", new HashMap<>());

        verify(workerResources, never()).getDlrService();
        verify(outWorker, never()).enqueueToRouter(any());
    }

    @Test
    void getHashedMessageID_GeneratesMd5() {
        String result = tracker.getHashedMessageID("msg-123");

        assertNotNull(result);
        assertFalse(result.isEmpty());
        assertEquals(32, result.length());
    }

    @Test
    void getHashedMessageID_NullInput_ReturnsEmpty() {
        String result = tracker.getHashedMessageID(null);

        assertEquals("", result);
    }

    @Test
    void createAndEnqueueDLR_SmppMessage_ResolvesAndEnqueues() throws InterruptedException {
        MessageState state = new MessageState("gw-123", "accountId", "systemId", "from", "to", null);
        state.setDeliveryChannel(MessageState.DeliveryChannel.SMPP);
        when(dlrService.resolveDlr("provider-1", "provider-message-456", 0, "0"))
                .thenReturn(java.util.Optional.of(state));

        tracker.createAndEnqueueDLR(
                1, "provider-message-456", "gw-123", "from", "to", "test body", 0, "0", new HashMap<>());

        verify(dlrService).resolveDlr("provider-1", "provider-message-456", 0, "0");
        ArgumentCaptor<StandardMessage> captor = ArgumentCaptor.forClass(StandardMessage.class);
        verify(outWorker).enqueueToRouter(captor.capture());
        assertEquals("accountId", captor.getValue().owner_id);
        assertEquals("systemId", captor.getValue().systemId);
    }

    @Test
    void createAndEnqueueDLR_KnownReassembledMessage_RestoresPartIds() throws InterruptedException {
        MessageState state = new MessageState("gw-123", "accountId", "systemId", "from", "to", null);
        state.setDeliveryChannel(MessageState.DeliveryChannel.SMPP);
        state.setReassembledParts(new ArrayList<>(List.of("part-1", "part-2")));
        when(dlrService.resolveDlr("provider-1", "provider-message-456", 1, "0"))
                .thenReturn(java.util.Optional.of(state));

        tracker.createAndEnqueueDLR(
                1, "provider-message-456", "gw-123", "from", "to", "test body", 1, "0", new HashMap<>());

        ArgumentCaptor<StandardMessage> captor = ArgumentCaptor.forClass(StandardMessage.class);
        verify(outWorker).enqueueToRouter(captor.capture());
        assertEquals(List.of("part-1", "part-2"), captor.getValue().reassembledParts);
    }

    @ParameterizedTest(name = "Resolved {0} receipt bypasses the router")
    @EnumSource(value = MessageState.DeliveryChannel.class, names = {"HTTP", "NONE"})
    void doesNotRouteNonSmppReceipts(MessageState.DeliveryChannel channel) throws InterruptedException {
        String callback = channel == MessageState.DeliveryChannel.HTTP ? "https://example.test/dlr" : null;
        var state = new MessageState("gw-id", "accountId", "systemId", "from", "to", callback);
        state.setDeliveryChannel(channel);
        when(dlrService.resolveDlr("provider-1", "provider-id", 1, "0")).thenReturn(Optional.of(state));

        tracker.createAndEnqueueDLR(
                1, "provider-id", "gw-id", "from", "to", "test body", 1, "0", new HashMap<>());

        verify(dlrService).resolveDlr("provider-1", "provider-id", 1, "0");
        verify(outWorker, never()).enqueueToRouter(any());
    }

    @Test
    void createAndEnqueueDLR_UnknownMessage_DoesNotEnqueue() throws InterruptedException {
        when(dlrService.resolveDlr("provider-1", "unknown", 0, "0"))
                .thenReturn(java.util.Optional.empty());

        tracker.createAndEnqueueDLR(1, "unknown", "gw-123", "from", "to", "test body", 0, "0", new HashMap<>());

        verify(dlrService).resolveDlr("provider-1", "unknown", 0, "0");
        verify(outWorker, never()).enqueueToRouter(any());
    }

}
