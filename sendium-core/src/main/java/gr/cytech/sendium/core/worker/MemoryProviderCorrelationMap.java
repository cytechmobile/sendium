package gr.cytech.sendium.core.worker;

import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@ApplicationScoped
@DefaultBean
public class MemoryProviderCorrelationMap implements ProviderCorrelationMap {
    private final ConcurrentMap<Key, Correlation> correlations = new ConcurrentHashMap<>();

    @Override
    public void put(Key key, Correlation correlation) {
        correlations.put(key, correlation);
    }

    @Override
    public Optional<Correlation> find(Key key) {
        return Optional.ofNullable(correlations.get(key));
    }

    @Override
    public void remove(Key key) {
        correlations.remove(key);
    }
}
