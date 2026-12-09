package gr.cytech.sendium.core.worker;

import java.util.List;
import java.util.Optional;

public interface DlrMessageStorage {
    void recordProviderAccepted(MessageState state, String providerName, String providerMessageId);

    Optional<MessageState> recordProviderRejected(MessageState state, String providerName,
                                                   String providerMessageId, int dlrState,
                                                   String errorCode);

    Optional<MessageState> resolveDlr(String providerName, String providerMessageId,
                                      MessageState.MessageStatus status, int dlrState, String errorCode);

    Optional<MessageState> getState(String sourceId);

    List<MessageState> listPendingSmppDeliveries(String systemId);

    List<MessageState> claimDueHttpDeliveries(int limit);

    Optional<MessageState> startDeliveryAttempt(String sourceId,
                                                MessageState.DeliveryChannel expectedChannel);

    boolean completeDelivery(String sourceId, int expectedAttempt);

    boolean retryDelivery(String sourceId, int expectedAttempt, String result, long nextAttemptAt);

    boolean failDelivery(String sourceId, int expectedAttempt, String result);

    boolean failInvalidDelivery(String sourceId, int expectedAttempt, String result);
}
