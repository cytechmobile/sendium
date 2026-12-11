package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Key;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Parsed provider receipt before the original submission has been found. */
public final class RawProviderDlr extends StandardMessage {
    private final Key providerKey;

    public RawProviderDlr(Key providerKey, String from, String to, String body,
                          int state, String errorCode, Map<String, String> tlvs) {
        this.providerKey = Objects.requireNonNull(providerKey);
        type = MSG_DLR;
        extrid = providerKey.providerMessageId();
        this.from = from;
        this.to = to;
        this.body = body;
        this.state = state;
        errcode = errorCode;
        this.tlvs = tlvs == null ? null : new HashMap<>(tlvs);
    }

    public Key providerKey() {
        return providerKey;
    }

    @Override
    public String routingWorkKind() {
        return "raw_provider_dlr";
    }
}
