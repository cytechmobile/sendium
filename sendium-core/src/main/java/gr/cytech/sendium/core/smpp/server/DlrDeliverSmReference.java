package gr.cytech.sendium.core.smpp.server;

import gr.cytech.sendium.core.message.StandardMessage;

public record DlrDeliverSmReference<M extends StandardMessage>(
        SmppServerSessionHandler<M> handler,
        DlrDeliveryBatch<M> batch,
        int partOrdinal,
        String receiptMessageId) {
}
