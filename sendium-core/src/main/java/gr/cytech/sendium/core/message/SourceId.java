package gr.cytech.sendium.core.message;

import java.util.Objects;
import java.util.UUID;

/** Identity of an original source message or SMPP part. */
public record SourceId(UUID value) {
    public SourceId {
        Objects.requireNonNull(value, "value");
    }
}
