package gr.cytech.sendium.core.worker;

import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;

@ApplicationScoped
@DefaultBean
public class MemoryProviderCorrelationMap implements ProviderCorrelationMap {
    private static final Duration CLEANUP_INTERVAL = Duration.ofHours(1);

    private final ConcurrentMap<Key, Correlation> correlations = new ConcurrentHashMap<>();
    private final AtomicReference<Instant> nextCleanup = new AtomicReference<>(Instant.MIN);
    private final Clock clock;

    public MemoryProviderCorrelationMap() {
        this(Clock.systemUTC());
    }

    MemoryProviderCorrelationMap(Clock clock) {
        this.clock = clock;
    }

    @Override
    public void put(Key key, Correlation correlation) {
        Instant now = clock.instant();
        evictExpired(now);
        if (!isExpired(correlation, now)) {
            correlations.put(key, correlation);
        }
    }

    @Override
    public Optional<Correlation> find(Key key) {
        Instant now = clock.instant();
        evictExpired(now);
        return Optional.ofNullable(correlations.computeIfPresent(key, (ignored, correlation) ->
                isExpired(correlation, now) ? null : correlation));
    }

    @Override
    public void remove(Key key, Correlation correlation) {
        correlations.remove(key, correlation);
    }

    private void evictExpired(Instant now) {
        Instant cleanup = nextCleanup.get();
        if (!now.isBefore(cleanup) && nextCleanup.compareAndSet(cleanup, now.plus(CLEANUP_INTERVAL))) {
            correlations.entrySet().removeIf(entry -> isExpired(entry.getValue(), now));
        }
    }

    private static boolean isExpired(Correlation correlation, Instant now) {
        return !now.isBefore(correlation.acceptedAt().plus(RETENTION));
    }
}
