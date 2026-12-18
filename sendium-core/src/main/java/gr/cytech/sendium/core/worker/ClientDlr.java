package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Correlation;

import java.util.HashMap;

/** Correlated receipt ready to route to the client forwarder. */
public final class ClientDlr extends ForwardWork {
    final boolean providerRejected;

    public ClientDlr(RawProviderDlr providerReceipt, Correlation correlation) {
        this(correlation.sourceId(), correlation.returnMetadata(), providerReceipt.extrid, providerReceipt.state,
                providerReceipt.errcode, false);
        body = providerReceipt.body;
        tlvs = providerReceipt.tlvs == null ? null : new HashMap<>(providerReceipt.tlvs);
    }

    public ClientDlr(String sourceId, DlrReturnMetadata metadata, String providerId, int deliveryState, String errorCode) {
        this(sourceId, metadata, providerId, deliveryState, errorCode, false);
    }

    private ClientDlr(String sourceId, DlrReturnMetadata metadata, String providerId, int deliveryState,
                      String errorCode, boolean providerRejected) {
        type = MSG_DLR;
        serial = sourceId;
        dlrReturnMetadata = metadata;
        owner_id = dlrReturnMetadata.accountId();
        systemId = dlrReturnMetadata.systemId();
        from = dlrReturnMetadata.destinationAddress();
        to = dlrReturnMetadata.sourceAddress();
        extrid = providerId;
        state = deliveryState;
        errcode = errorCode;
        this.providerRejected = providerRejected;
    }

    public static ClientDlr providerRejection(StandardMessage original, String providerId, String errorCode) {
        return new ClientDlr(original.serial, original.dlrReturnMetadata, providerId, DLR_STAT_FAILED, errorCode, true);
    }

    public boolean isProviderRejected() {
        return providerRejected;
    }

    @Override
    public String routingWorkKind() {
        return "client_dlr";
    }
}
