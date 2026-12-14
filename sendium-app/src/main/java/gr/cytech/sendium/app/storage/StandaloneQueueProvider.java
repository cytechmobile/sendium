package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.InMemoryQueueProvider;
import gr.cytech.sendium.core.queue.PostgresqlQueue;
import gr.cytech.sendium.core.queue.Queue;
import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.InjectableInstance;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;

import java.util.concurrent.ConcurrentHashMap;

/** Selects standalone worker storage while preserving the existing memory router queue. */
@ApplicationScoped
@Alternative
@Priority(1)
public class StandaloneQueueProvider extends InMemoryQueueProvider {
    @Inject Config config;
    @Inject SendiumConfigurationHandler workerConfiguration;
    @Inject @DataSource("outbound") InjectableInstance<AgroalDataSource> dataSources;

    private final ConcurrentHashMap<String, PostgresqlQueue> postgresqlWorkers = new ConcurrentHashMap<>();

    @Override
    @SuppressWarnings("unchecked")
    public <T extends StandardMessage> Queue<T> subscribe(String subscriber, String queueName, boolean priorities) {
        if (!config.getOptionalValue("sendium.message.accepted.enabled", Boolean.class).orElse(false)) {
            return super.subscribe(subscriber, queueName, priorities);
        }
        String instance = subscriber.substring(subscriber.indexOf('.') + 1);
        String backend = workerConfiguration.getPrpt("outSms.instance." + instance + ".queue.backend");
        var existing = postgresqlWorkers.get(subscriber);
        if (existing != null || "postgresql".equals(backend)) {
            var queue = existing != null ? existing : postgresqlWorkers.computeIfAbsent(subscriber,
                    ignored -> PostgresqlQueue.worker(postgresqlDataSource(), instance, priorities));
            queue.setHonourPriorities(priorities);
            return (Queue<T>) queue;
        }
        if (backend == null || backend.isBlank() || "memory".equals(backend)) {
            return super.subscribe(subscriber, queueName, priorities);
        }
        throw new IllegalArgumentException("queueConfiguration|error|reason:unsupportedWorkerBackend");
    }

    @Override
    public void unsubscribe(String subscriber, String queueName) {
        if (postgresqlWorkers.remove(subscriber) == null) {
            super.unsubscribe(subscriber, queueName);
        }
    }

    AgroalDataSource postgresqlDataSource() {
        if (dataSources.isUnsatisfied() || !dataSources.getHandle().getBean().isActive()) {
            throw new IllegalStateException("queueConfiguration|error|reason:postgresqlDatasourceInactive");
        }
        return dataSources.get();
    }
}
