package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Correlation;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Key;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** Routable provider acceptance; carries receipt metadata without copying the SMS body. */
public final class ProviderSubmitResult extends StandardMessage {
    private final Key providerKey;
    private final Correlation correlation;

    public ProviderSubmitResult(StandardMessage original, Key providerKey, Instant acceptedAt) {
        this.providerKey = Objects.requireNonNull(providerKey);
        correlation = original.dlrReturnMetadata == null ? null :
                new Correlation(original.serial, original.dlrReturnMetadata, acceptedAt);
        type = MSG_PROVIDER_SUBMIT_RESULT;
        serial = original.serial;
        priority = original.priority;
        owner_id = original.owner_id;
        systemId = original.systemId;
        from = original.from;
        to = original.to;
        extrid = providerKey.providerMessageId();
        dlrReturnMetadata = original.dlrReturnMetadata;
    }

    public Key providerKey() {
        return providerKey;
    }

    public Optional<Correlation> correlation() {
        return Optional.ofNullable(correlation);
    }
}
