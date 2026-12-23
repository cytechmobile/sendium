package gr.cytech.sendium.app.outbound;

import gr.cytech.sendium.core.worker.FileProviderCorrelationMap;
import gr.cytech.sendium.core.worker.MemoryProviderCorrelationMap;
import gr.cytech.sendium.core.worker.PostgresqlProviderCorrelationMap;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.Config;

/** Selects correlation storage independently of standalone queue backends. */
@ApplicationScoped
class StandaloneCorrelationStorage {
    @Produces
    @Singleton
    @Startup
    ProviderCorrelationMap providerCorrelations(Config config, StandaloneQueueProvider queues) {
        return switch (config.getOptionalValue("sendium.message.provider-correlation.backend", String.class).orElse("memory")) {
            case "memory" -> new MemoryProviderCorrelationMap();
            case "file" -> new FileProviderCorrelationMap(StandaloneQueueProvider.fileDirectory(config));
            case "postgresql" -> new PostgresqlProviderCorrelationMap(queues.postgresqlDataSource());
            default -> throw new IllegalArgumentException("providerCorrelation|error|reason:unsupportedBackend");
        };
    }

    void closeCorrelationStorage(@Observes ShutdownEvent event, ProviderCorrelationMap correlations) {
        if (correlations instanceof PostgresqlProviderCorrelationMap postgres) {
            postgres.close();
        }
    }
}
