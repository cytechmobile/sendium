package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.MessageTrace;
import gr.cytech.sendium.util.SecurityUtils;
import gr.cytech.sendium.util.SensitiveLogSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import static gr.cytech.sendium.util.ApplicationLog.field;

public class StandardMessageTracker implements Tracker<StandardMessage> {

    private static final Logger logger = LoggerFactory.getLogger(StandardMessageTracker.class);
    AbstractOutWorker<StandardMessage> outWorker;

    public StandardMessageTracker(AbstractOutWorker<StandardMessage> worker) {
        this.outWorker = worker;
    }

    @Override
    public void init() {
        logger.info("StandardMessageTracker initialized");
    }

    @Override
    public boolean stop() {
        logger.info("StandardMessageTracker stopping");
        return true;
    }

    @Override
    public void configure(String key, String newValue, String oldValue) {
        logger.debug("Configure: key={}, newValue={}, oldValue={}",
                key,
                SensitiveLogSanitizer.maskValue(key, newValue),
                SensitiveLogSanitizer.maskValue(key, oldValue));
    }

    @Override
    public int updateSendStatusAndExtID(String hashedProviderMessageId, StandardMessage message,
                                        String providerMessageId) {
        String gatewayMessageId = message.serial;
        String providerName = outWorker.getDlrProviderName();
        if (gatewayMessageId == null || gatewayMessageId.isBlank() ||
                providerName == null || providerName.isBlank() ||
                providerMessageId == null || providerMessageId.isBlank()) {
            logger.warn("linkProviderMessage|error|reason:invalid_correlation_identifiers|gatewayMsgId:{}|providerMessageId:{}",
                    MessageTrace.value(gatewayMessageId), MessageTrace.value(providerMessageId));
            return 0;
        }
        if (!outWorker.getWorkerResources().isDlrPersistenceEnabled()) {
            return 0;
        }
        Optional<MessageState> state = toMessageState(message);
        if (state.isEmpty()) {
            return 0;
        }

        outWorker.getWorkerResources().getDlrService()
                .recordProviderAcceptedAsync(state.get(), providerName, providerMessageId)
                .whenComplete((ignored, failure) -> {
                    if (failure != null) {
                        logger.error("linkProviderMessage|error|gatewayMsgId:{}|providerMessageId:{}",
                                MessageTrace.value(gatewayMessageId), MessageTrace.value(providerMessageId), failure);
                    } else if (MessageTrace.shouldLog(outWorker.getConfigurationProvider(), MessageTrace.EVENT_PROVIDER_LINKED)) {
                        ApplicationLog.write(logger.atInfo(), "linkProviderMessage", ApplicationLog.Status.SUCCESS,
                                field("providerMessageId", providerMessageId), field("gatewayMsgId", gatewayMessageId));
                    }
                });
        return 1;
    }

    @Override
    public CompletionStage<Void> handoffProviderAccepted(String hashedProviderMessageId, StandardMessage message,
                                                         String providerMessageId) {
        if (!outWorker.getWorkerResources().isDlrPersistenceEnabled()) {
            return CompletableFuture.completedStage(null);
        }
        Optional<MessageState> state = toMessageState(message);
        if (state.isEmpty()) {
            return CompletableFuture.completedStage(null);
        }
        String gatewayMessageId = message.serial;
        String providerName = outWorker.getDlrProviderName();
        return outWorker.getWorkerResources().getDlrService()
                .recordProviderAcceptedAsync(state.get(), providerName, providerMessageId)
                .thenAccept(ignored -> {
                    if (MessageTrace.shouldLog(outWorker.getConfigurationProvider(), MessageTrace.EVENT_PROVIDER_LINKED)) {
                        ApplicationLog.write(logger.atInfo(), "linkProviderMessage", ApplicationLog.Status.SUCCESS,
                                field("providerMessageId", providerMessageId), field("gatewayMsgId", gatewayMessageId));
                    }
                });
    }

    @Override
    public String getHashedMessageID(String messageId) {
        //note in case of smppclient this method is overridden
        if (messageId == null || messageId.isEmpty()) {
            return "";
        }
        return SecurityUtils.generateMD5(outWorker.getType().concat(messageId));
    }

    @Override
    public String getVendorPriceGateway() {
        return "";
    }

    @Override
    public void createAndEnqueueDLR(int mqid, String providerMessageId, String hashedProviderMessageId,
                                    String from, String to,
                                    String body, int state, String errorCode, HashMap<String, String> tlvs) {
        if (!outWorker.getWorkerResources().isDlrPersistenceEnabled()) {
            return;
        }

        Optional<MessageState> optState = outWorker.getWorkerResources().getDlrService()
                .resolveDlr(outWorker.getDlrProviderName(), providerMessageId, state, errorCode);

        if (optState.isPresent()) {
            MessageState msgState = optState.get();
            if (msgState.getDeliveryChannel() != MessageState.DeliveryChannel.SMPP) {
                return;
            }
            enqueueDlr(msgState, providerMessageId, body, state, errorCode);
        } else {
            logger.warn("receiveDlr|unresolved|reason:unknown_or_expired_provider_message|providerMessageId:{}",
                    MessageTrace.value(providerMessageId));
        }
    }

    @Override
    public boolean isDlrProcessingAsynchronous() {
        return outWorker.getWorkerResources().isDlrPersistenceEnabled();
    }

    @Override
    public CompletionStage<Void> createAndEnqueueDlrAsync(int mqid, String providerMessageId,
            String hashedProviderMessageId, String from, String to, String body, int state,
            String errorCode, HashMap<String, String> tlvs) {
        if (!outWorker.getWorkerResources().isDlrPersistenceEnabled()) {
            return CompletableFuture.completedFuture(null);
        }
        return outWorker.getWorkerResources().getDlrService()
                .resolveDlrAsync(outWorker.getDlrProviderName(), providerMessageId, state, errorCode)
                .thenAccept(resolved -> {
                    if (resolved.isEmpty()) {
                        logger.warn("receiveDlr|unresolved|reason:unknown_or_expired_provider_message|providerMessageId:{}",
                                MessageTrace.value(providerMessageId));
                    } else if (resolved.get().getDeliveryChannel() == MessageState.DeliveryChannel.SMPP) {
                        enqueueDlr(resolved.get(), providerMessageId, body, state, errorCode);
                    }
                });
    }

    @Override
    public void createAndEnqueueSubmissionFailure(StandardMessage message, String providerMessageId,
                                                   String hashedProviderMessageId, String body,
                                                   int state, String errorCode,
                                                    HashMap<String, String> tlvs) {
        String gatewayMessageId = message.serial;
        recordSubmissionFailure(message, providerMessageId, body, state, errorCode, false)
                .whenComplete((ignored, failure) -> {
                    if (failure != null) {
                        logger.error("recordProviderRejection|error|gatewayMsgId:{}", MessageTrace.value(gatewayMessageId), failure);
                    }
                });
    }

    @Override
    public CompletionStage<Void> handoffSubmissionFailure(StandardMessage message,
            String providerMessageId, String hashedProviderMessageId, String body, int state, String errorCode) {
        return recordSubmissionFailure(message, providerMessageId, body, state, errorCode, true);
    }

    private CompletionStage<Void> recordSubmissionFailure(StandardMessage message, String providerMessageId, String body,
                                                          int state, String errorCode, boolean strict) {
        if (!outWorker.getWorkerResources().isDlrPersistenceEnabled()) {
            return CompletableFuture.completedStage(null);
        }
        Optional<MessageState> returnState = toMessageState(message);
        if (returnState.isEmpty()) {
            return CompletableFuture.completedStage(null);
        }
        String providerName = outWorker.getDlrProviderName();
        return outWorker.getWorkerResources().getDlrService()
                .recordProviderRejectedAsync(returnState.get(), providerName, providerMessageId, state, errorCode)
                .thenAccept(rejected -> rejected.filter(result -> result.getDeliveryChannel() == MessageState.DeliveryChannel.SMPP)
                        .ifPresent(result -> enqueueDlr(result, providerMessageId, body, state, errorCode, strict)));
    }

    private Optional<MessageState> toMessageState(StandardMessage message) {
        DlrReturnMetadata metadata = message.dlrReturnMetadata;
        if (metadata == null) {
            return Optional.empty();
        }
        MessageState state = new MessageState(message.serial, metadata.accountId(), metadata.systemId(),
                metadata.sourceAddress(), metadata.destinationAddress(), metadata.forwardDlrUrl());
        state.setDlrMask(metadata.dlrMask());
        state.setDeliveryChannel(MessageState.DeliveryChannel.valueOf(metadata.channel().name()));
        state.setHttpCallbackFormat(metadata.httpCallbackFormat());
        state.setReassembledParts(message.reassembledParts);
        return Optional.of(state);
    }

    private void enqueueDlr(MessageState state, String providerMessageId, String body,
                             int dlrState, String errorCode) {
        enqueueDlr(state, providerMessageId, body, dlrState, errorCode, false);
    }

    private void enqueueDlr(MessageState state, String providerMessageId, String body,
                             int dlrState, String errorCode, boolean strict) {
        StandardMessage dlrMsg = new StandardMessage();
        dlrMsg.serial = state.getGatewayMsgId();
        dlrMsg.from = state.getDestAddr();
        dlrMsg.to = state.getSourceAddr();
        dlrMsg.body = body;
        dlrMsg.state = dlrState;
        dlrMsg.errcode = errorCode != null ? errorCode : "";
        dlrMsg.systemId = state.getSystemId();
        dlrMsg.owner_id = state.getAccountId();
        var reassembledParts = state.getReassembledParts();
        dlrMsg.reassembledParts = reassembledParts == null ? null : new ArrayList<>(reassembledParts);
        dlrMsg.type = StandardMessage.MSG_DLR;
        try {
            outWorker.enqueueToRouter(dlrMsg);
        } catch (InterruptedException ie) {
            if (strict) {
                Thread.currentThread().interrupt();
                throw new DlrStorageException("Submission failure DLR handoff interrupted", ie);
            }
            outWorker.handleException(ie);
        }
        if (MessageTrace.shouldLog(outWorker.getConfigurationProvider(), MessageTrace.EVENT_DLR)) {
            logger.info("receiveDlr|processed|deliveryStatus:{}|providerMessageId:{}|{}", dlrState,
                    MessageTrace.value(providerMessageId), MessageTrace.identifiers(dlrMsg));
        }
    }

    @Override
    public int getConfiguredMccMnc() {
        return 0;
    }

}
