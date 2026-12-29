package gr.cytech.sendium.app.outbound;

import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.FileQueue;
import gr.cytech.sendium.core.queue.InMemoryQueueProvider;
import gr.cytech.sendium.core.queue.PostgresqlQueue;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.util.ApplicationLog;
import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.InjectableInstance;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

@ApplicationScoped
@Alternative
@Priority(1)
public class StandaloneQueueProvider extends InMemoryQueueProvider {
    @Inject Config config;
    @Inject SendiumConfigurationHandler workerConfiguration;
    @Inject @DataSource("outbound") InjectableInstance<AgroalDataSource> dataSources;

    private final ConcurrentHashMap<String, Queue<StandardMessage>> persistentWorkers = new ConcurrentHashMap<>();

    static Queue<StandardMessage> createAcceptedQueue(Config config, InjectableInstance<AgroalDataSource> dataSources) {
        return switch (config.getOptionalValue("sendium.message.accepted.backend", String.class).orElse("memory")) {
            case "memory" -> new Queue<>(new LinkedBlockingQueue<>(
                    positiveSetting(config, "sendium.message.accepted.capacity", 10000)));
            case "file" -> FileQueue.accepted(fileDirectory(config));
            case "postgresql" -> PostgresqlQueue.accepted(postgresqlDataSource(dataSources));
            default -> throw new IllegalArgumentException("queueConfiguration|error|reason:unsupportedAcceptedBackend");
        };
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T extends StandardMessage> Queue<T> subscribe(String subscriber, String queueName, boolean priorities) {
        String instance = subscriber.substring(subscriber.indexOf('.') + 1);
        String backend = workerConfiguration.getPrpt("outSms.instance." + instance + ".queue.backend");
        var existing = persistentWorkers.get(subscriber);
        if (existing != null) {
            existing.setHonourPriorities(priorities);
            return (Queue<T>) existing;
        }
        if (backend == null || backend.isBlank() || "memory".equals(backend)) {
            return super.subscribe(subscriber, queueName, priorities);
        }
        return (Queue<T>) persistentWorkers.computeIfAbsent(subscriber, ignored -> switch (backend) {
            case "postgresql" -> postgresqlWorker(instance, priorities);
            case "file" -> FileQueue.worker(fileDirectory(config), instance, priorities);
            default -> throw new IllegalArgumentException("queueConfiguration|error|reason:unsupportedWorkerBackend");
        });
    }

    @Override
    public void unsubscribe(String subscriber, String queueName) {
        var queue = persistentWorkers.remove(subscriber);
        if (queue instanceof PostgresqlQueue postgres) {
            postgres.close();
        } else if (queue == null) {
            super.unsubscribe(subscriber, queueName);
        }
    }

    private PostgresqlQueue postgresqlWorker(String instance, boolean priorities) {
        String prefix = "outSms.instance." + instance + ".queue.enqueue-batch.";
        return PostgresqlQueue.worker(postgresqlDataSource(), instance, priorities, () -> new PostgresqlQueue.EnqueueBatchSettings(
                batchSetting(prefix + "size", "50"), batchSetting(prefix + "max-wait-ms", "100")));
    }

    private int batchSetting(String key, String fallback) {
        try {
            return Integer.parseInt(workerConfiguration.getPrpt(key, fallback));
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException(ApplicationLog.format("queueConfiguration", ApplicationLog.Status.ERROR,
                    ApplicationLog.field("reason", "invalidInteger"), ApplicationLog.field("setting", key)));
        }
    }

    AgroalDataSource postgresqlDataSource() {
        return postgresqlDataSource(dataSources);
    }

    private static AgroalDataSource postgresqlDataSource(InjectableInstance<AgroalDataSource> dataSources) {
        if (dataSources.isUnsatisfied() || !dataSources.getHandle().getBean().isActive()) {
            throw new IllegalStateException("queueConfiguration|error|reason:postgresqlDatasourceInactive");
        }
        return dataSources.get();
    }

    static int positiveSetting(Config config, String setting, int defaultValue) {
        int value = config.getOptionalValue(setting, Integer.class).orElse(defaultValue);
        if (value <= 0) {
            throw new IllegalArgumentException(ApplicationLog.format("messageStorageConfiguration", ApplicationLog.Status.ERROR,
                    ApplicationLog.field("reason", "nonPositiveValue"), ApplicationLog.field("setting", setting)));
        }
        return value;
    }

    static Path fileDirectory(Config config) {
        String setting = "sendium.message.file.path";
        String value = config.getOptionalValue(setting, String.class).orElse("");
        if (value.isBlank()) {
            throw new IllegalArgumentException("outboundFile|error|reason:missingDirectory|setting:" + setting);
        }
        try {
            return Path.of(value);
        } catch (InvalidPathException failure) {
            throw new IllegalArgumentException("outboundFile|error|reason:invalidDirectory|setting:" + setting);
        }
    }
}
