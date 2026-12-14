package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Correlation;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Key;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class FileCorrelationMapTest {
    @TempDir Path directory;

    @Test
    void reopensOnlyActiveMappings() {
        var now = Instant.parse("2026-12-14T12:30:45.123456Z");
        var map = new FileProviderCorrelationMap(directory, Clock.fixed(now, ZoneOffset.UTC));
        var active = new Key("carrier_a", "active");
        var removed = new Key("carrier_a", "removed");
        var expired = new Key("carrier_a", "expired");
        var returnMetadata = DlrReturnMetadata.httpJson("account", "source", "recipient", "https://example.test/dlr");
        var original = new Correlation("source-id", returnMetadata, now);
        var older = new Correlation("older-id", returnMetadata, now.minus(ProviderCorrelationMap.RETENTION).plusSeconds(1));
        map.put(active, older);
        map.put(active, original);
        map.remove(active, older);
        map.put(removed, original);
        map.remove(removed, original);
        map.put(expired, older);

        var reopened = new FileProviderCorrelationMap(directory, Clock.fixed(now.plusSeconds(1), ZoneOffset.UTC));
        assertThat(reopened.find(active)).contains(original);
        assertThat(reopened.find(removed)).isEmpty();
        assertThat(reopened.find(expired)).isEmpty();
    }
}
