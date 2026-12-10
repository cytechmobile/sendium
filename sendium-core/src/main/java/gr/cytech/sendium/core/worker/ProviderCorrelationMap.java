package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.DlrReturnMetadata;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** Maps a provider's message ID in its namespace to the metadata for one client receipt. */
public interface ProviderCorrelationMap {
    Duration RETENTION = Duration.ofDays(7);

    void put(Key key, Correlation correlation);

    Optional<Correlation> find(Key key);

    /** Removes the observed mapping without deleting a replacement written for the same key. */
    void remove(Key key, Correlation correlation);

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
