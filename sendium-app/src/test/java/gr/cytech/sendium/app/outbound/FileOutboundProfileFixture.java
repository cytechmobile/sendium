package gr.cytech.sendium.app.outbound;

import gr.cytech.sendium.core.worker.ProviderCorrelationMap;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
import io.quarkus.test.QuarkusExtensionTest;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static gr.cytech.sendium.app.outbound.OutboundDelivery.get;
import static org.assertj.core.api.Assertions.assertThat;

final class FileOutboundProfileFixture {
    private final MemoryOnlyProviderFixture provider = new MemoryOnlyProviderFixture();
    private Path directory;

    QuarkusExtensionTest application(PostgreSQLContainer postgres) {
        var app = new QuarkusExtensionTest()
                .withApplicationRoot(archive -> archive.addClasses(StandaloneOutboundPipeline.class,
                        StandaloneQueueProvider.class,
                        StandaloneCorrelationStorage.class, MemoryOnlyProviderFixture.class, MemoryOnlyProviderFixture.Probe.class,
                        FileOutboundProfileFixture.class, OutboundDelivery.class))
                .overrideConfigKey("sendium.message.accepted.backend", "file")
                .overrideConfigKey("sendium.message.accepted.poll-batch-size", "4")
                .overrideConfigKey("sendium.message.provider-correlation.backend", postgres == null ? "file" : "postgresql")
                .overrideConfigKey("sendium.dlr.persistence.enabled", "false")
                .overrideConfigKey("quarkus.datasource.dlr.active", "false")
                .overrideConfigKey("quarkus.flyway.dlr.active", "false")
                .overrideConfigKey("quarkus.datasource.outbound.db-kind", "postgresql")
                .overrideConfigKey("quarkus.datasource.outbound.devservices.enabled", "false")
                .overrideConfigKey("quarkus.datasource.outbound.active", Boolean.toString(postgres != null))
                .overrideConfigKey("quarkus.flyway.outbound.active", Boolean.toString(postgres != null))
                .overrideConfigKey("quarkus.flyway.outbound.locations", "db/sendium-outbound/postgresql")
                .overrideConfigKey("quarkus.flyway.outbound.schemas", "sendium_outbound")
                .overrideConfigKey("quarkus.flyway.outbound.migrate-at-start", Boolean.toString(postgres != null))
                .overrideConfigKey("quarkus.http.test-port", "0");
        return app.setBeforeAllCustomizer(() -> {
            if (postgres != null) {
                postgres.start();
                app.overrideRuntimeConfigKey("quarkus.datasource.outbound.jdbc.url", postgres.getJdbcUrl());
                app.overrideRuntimeConfigKey("quarkus.datasource.outbound.username", postgres.getUsername());
                app.overrideRuntimeConfigKey("quarkus.datasource.outbound.password", postgres.getPassword());
            }
            var settings = provider.start();
            settings.forEach(app::overrideRuntimeConfigKey);
            try {
                directory = Files.createTempDirectory("sendium-outbound-file-profile-");
                app.overrideRuntimeConfigKey("sendium.message.file.path", directory.toString());
                String workerBackends = postgres == null ? """
                        outSms.instance.provider.queue.backend=file
                        outSms.instance.correlate.queue.backend=file
                        outSms.instance.dlrforward.queue.backend=file
                        outSms.instance.moforward.queue.backend=file
                        """ : """
                        outSms.instance.provider.queue.backend=postgresql
                        outSms.instance.correlate.queue.backend=memory
                        outSms.instance.dlrforward.queue.backend=file
                        outSms.instance.moforward.queue.backend=memory
                        """;
                Files.writeString(Path.of(settings.get("smsg.properties.file.path")), "\n" + workerBackends,
                        StandardOpenOption.APPEND);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }).setAfterUndeployListener(() -> {
            try {
                provider.stop();
                if (directory != null) {
                    try (var files = Files.list(directory)) {
                        for (var file : files.toList()) {
                            Files.delete(file);
                        }
                    }
                    Files.delete(directory);
                }
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            } finally {
                if (postgres != null) {
                    postgres.stop();
                }
            }
        });
    }

    static void verifyDelivery(URI sendsms, URI provider, OutgoingWorkerManager workers,
                               ProviderCorrelationMap correlations) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var delivery = OutboundDelivery.submitAndSendReceipt(client, sendsms, provider, workers, correlations);
            delivery.verifyReceipt(client, provider);
            assertThat(get(client, provider.resolve("/send-mo")).statusCode()).isEqualTo(200);
            assertThat(get(client, provider.resolve("/observed-mo")).body()).contains("\"text\":\"memory-mo\"");
        }
    }
}
