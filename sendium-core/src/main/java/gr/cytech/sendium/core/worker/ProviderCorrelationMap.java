package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.DlrReturnMetadata;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** Maps a provider's message ID in its namespace to the metadata for one client receipt. */
public interface ProviderCorrelationMap {
    void put(Key key, Correlation correlation);

    Optional<Correlation> find(Key key);

    void remove(Key key);

    record Key(String providerName, String providerMessageId) {
        public Key {
            if (providerName == null || providerName.isBlank() || providerMessageId == null || providerMessageId.isBlank()) {
                throw new IllegalArgumentException("providerCorrelation|error|reason:invalidProviderKey");
            }
        }
    }

    record Correlation(String sourceId, DlrReturnMetadata returnMetadata, Instant acceptedAt) {
        public Correlation {
            Objects.requireNonNull(sourceId);
            Objects.requireNonNull(returnMetadata);
            Objects.requireNonNull(acceptedAt);
        }
    }
}
