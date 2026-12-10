package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Correlation;

import java.util.HashMap;

/** Correlated receipt ready to route to the client forwarder. */
public final class ClientDlr extends StandardMessage {
    public ClientDlr(RawProviderDlr providerReceipt, Correlation correlation) {
        type = MSG_DLR;
        serial = correlation.sourceId();
        dlrReturnMetadata = correlation.returnMetadata();
        owner_id = dlrReturnMetadata.accountId();
        systemId = dlrReturnMetadata.systemId();
        from = dlrReturnMetadata.destinationAddress();
        to = dlrReturnMetadata.sourceAddress();
        extrid = providerReceipt.providerKey().providerMessageId();
        body = providerReceipt.body;
        state = providerReceipt.state;
        errcode = providerReceipt.errcode;
        tlvs = providerReceipt.tlvs == null ? null : new HashMap<>(providerReceipt.tlvs);
    }
}
