package gr.cytech.sendium.core.dlr;

import gr.cytech.sendium.core.message.StandardMessage;
import io.quarkus.arc.properties.IfBuildProperty;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

@ApplicationScoped
@IfBuildProperty(name = "sendium.dlr.persistence.enabled", stringValue = "true", enableIfMissing = false)
public class DlrService {
    @Inject
    DlrStorage storage;

    @Inject
    ProviderDlrProcessor processor;

    public boolean isProcessingDisabled() {
        return storage instanceof ManagedDlrStorage managed && managed.isProcessingDisabled();
    }

    public CompletionStage<Optional<MessageState>> recordProviderAcceptedAsync(
            MessageState state, String providerName, String providerMessageId) {
        if (isProcessingDisabled()) {
            return CompletableFuture.failedStage(new DlrStorageException("dlrProvider|error|reason:handlingDisabled"));
        }
        return processor.submit(new ProviderDlrEvent.Accepted(state, providerName, providerMessageId));
    }

    public CompletionStage<Optional<MessageState>> recordProviderRejectedAsync(
            MessageState state, String providerName, String providerMessageId, int dlrState, String errorCode) {
        if (isProcessingDisabled()) {
            return CompletableFuture.failedStage(new DlrStorageException("dlrProvider|error|reason:handlingDisabled"));
        }
        return processor.submit(new ProviderDlrEvent.Rejected(state, providerName, providerMessageId, dlrState, errorCode));
    }

    public CompletionStage<Optional<MessageState>> resolveDlrAsync(
            String providerName, String providerMessageId, int dlrState, String errorCode) {
        if (isProcessingDisabled() || !isTerminalDlrState(dlrState)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return processor.submit(new ProviderDlrEvent.Receipt(
                providerName, providerMessageId, mapDlrState(dlrState), dlrState, errorCode));
    }

    public void recordProviderAccepted(MessageState state, String providerName, String providerMessageId) {
        storage.recordProviderAccepted(state, providerName, providerMessageId);
    }

    public Optional<MessageState> recordProviderRejected(MessageState state, String providerName,
                                                          String providerMessageId, int dlrState,
                                                          String errorCode) {
        return storage.recordProviderRejected(
                state, providerName, providerMessageId, dlrState, errorCode);
    }

    public Optional<MessageState> resolveDlr(String providerName, String providerMessageId, int dlrState,
                                             String errorCode) {
        if (!isTerminalDlrState(dlrState)) {
            return Optional.empty();
        }
        return storage.resolveDlr(
                providerName, providerMessageId, mapDlrState(dlrState), dlrState, errorCode);
    }

    public static boolean isTerminalDlrState(int dlrState) {
        return dlrState != StandardMessage.DLR_STAT_ACCEPTD &&
                dlrState != StandardMessage.DLR_STAT_BUFFRED;
    }

    public Optional<MessageState> getState(String gatewayMsgId) {
        return storage.getState(gatewayMsgId);
    }

    public List<MessageState> listPendingSmppDeliveries(String systemId) {
        return storage.listPendingSmppDeliveries(systemId);
    }

    public List<MessageState> claimDueHttpDeliveries(int limit) {
        return storage.claimDueHttpDeliveries(limit);
    }

    public Optional<MessageState> startDeliveryAttempt(String gatewayMsgId,
                                                       MessageState.DeliveryChannel expectedChannel) {
        return storage.startDeliveryAttempt(gatewayMsgId, expectedChannel);
    }

    public boolean completeDelivery(String gatewayMsgId, int expectedAttempt) {
        return storage.completeDelivery(gatewayMsgId, expectedAttempt);
    }

    public boolean retryDelivery(String gatewayMsgId, int expectedAttempt, String result, long nextAttemptAt) {
        return storage.retryDelivery(gatewayMsgId, expectedAttempt, result, nextAttemptAt);
    }

    public boolean failDelivery(String gatewayMsgId, int expectedAttempt, String result) {
        return storage.failDelivery(gatewayMsgId, expectedAttempt, result);
    }

    public boolean failInvalidDelivery(String gatewayMsgId, int expectedAttempt, String result) {
        return storage.failInvalidDelivery(gatewayMsgId, expectedAttempt, result);
    }

    public static MessageState.MessageStatus mapDlrState(int dlrState) {
        return switch (dlrState) {
            case StandardMessage.DLR_STAT_DELIVRD, StandardMessage.DLR_STAT_SEEN ->
                MessageState.MessageStatus.DELIVERED;
            default -> MessageState.MessageStatus.FAILED;
        };
    }
}
