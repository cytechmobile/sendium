package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.PostgresqlQueue;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlQueueProfileIT {
    private static final PostgreSQLContainer POSTGRESQL = new PostgreSQLContainer("postgres:17-alpine");

    @RegisterExtension
    static final QuarkusExtensionTest APP = application();

    @Inject SendiumConfigurationHandler configuration;
    @Inject OutgoingWorkerManager workers;
    @Inject @Named("accepted") Queue<StandardMessage> accepted;

    private static QuarkusExtensionTest application() {
        var fixture = new MemoryOnlyProviderFixture();
        var app = new QuarkusExtensionTest()
                .withApplicationRoot(archive -> archive.addClasses(StandaloneOutboundPipeline.class,
                        StandaloneOutboundPipeline.LifecycleRouting.class, StandaloneMessageSnapshot.class,
                        StandaloneMessageStorage.class, MessageStorageProfile.class, StandaloneQueueProvider.class,
                        MemoryOnlyProviderFixture.class, MemoryOnlyProviderFixture.Probe.class))
                .overrideConfigKey("sendium.message.accepted.enabled", "true")
                .overrideConfigKey("sendium.message.accepted.backend", "postgresql")
                .overrideConfigKey("sendium.dlr.persistence.enabled", "false")
                .overrideConfigKey("quarkus.datasource.dlr.active", "false")
                .overrideConfigKey("quarkus.flyway.dlr.active", "false")
                .overrideConfigKey("quarkus.datasource.outbound.db-kind", "postgresql")
                .overrideConfigKey("quarkus.datasource.outbound.devservices.enabled", "false")
                .overrideConfigKey("quarkus.flyway.outbound.locations", "db/sendium-outbound/postgresql")
                .overrideConfigKey("quarkus.flyway.outbound.schemas", "sendium_outbound")
                .overrideConfigKey("quarkus.flyway.outbound.migrate-at-start", "true")
                .overrideConfigKey("quarkus.http.test-port", "0");
        return app.setBeforeAllCustomizer(() -> {
            POSTGRESQL.start();
            app.overrideRuntimeConfigKey("quarkus.datasource.outbound.jdbc.url", POSTGRESQL.getJdbcUrl());
            app.overrideRuntimeConfigKey("quarkus.datasource.outbound.username", POSTGRESQL.getUsername());
            app.overrideRuntimeConfigKey("quarkus.datasource.outbound.password", POSTGRESQL.getPassword());
            fixture.start().forEach(app::overrideRuntimeConfigKey);
        }).setAfterUndeployListener(() -> {
            fixture.stop();
            POSTGRESQL.stop();
        });
    }

    @Test
    void oneWorkerUsesPostgresqlAndAnotherUsesMemory() {
        assertThat(accepted).isInstanceOf(PostgresqlQueue.class);
        enablePostgresqlWorker("mixed");
        assertThat(worker("mixed").getMsgQueue()).isInstanceOf(PostgresqlQueue.class);
        assertThat(worker("moforward").getMsgQueue()).isNotInstanceOf(PostgresqlQueue.class);
    }

    @Test
    void postgresqlWorkersUseSeparateNamedTables() {
        enablePostgresqlWorker("carrier_a");
        enablePostgresqlWorker("carrier_b");
        var first = worker("carrier_a").getMsgQueue();
        var second = worker("carrier_b").getMsgQueue();
        assertThat(first.toString()).isEqualTo("sendium_outbound.carrier_a_queue");
        assertThat(second.toString()).isEqualTo("sendium_outbound.carrier_b_queue");
        assertThat(first.offer(message("a"))).isTrue();
        assertThat(second.offer(message("b"))).isTrue();
        assertThat(((StandardMessage) first.poll()).serial).isEqualTo("a");
        assertThat(((StandardMessage) second.poll()).serial).isEqualTo("b");
    }

    @Test
    void enablesPostgresqlWorkerLive() {
        assertThat(workers.getWorkersCopy()).noneMatch(worker -> "live".equals(worker.getInstanceName()));
        enablePostgresqlWorker("live");
        var queue = worker("live").getMsgQueue();
        assertThat(queue.offer(message("live"))).isTrue();
        assertThat(((StandardMessage) queue.poll()).serial).isEqualTo("live");
    }

    @Test
    void reenablesPostgresqlWorkerWithBacklog() {
        enablePostgresqlWorker("backlog");
        assertThat(worker("backlog").getMsgQueue().offer(message("backlog"))).isTrue();
        configuration.setPropertyAndNotify("outSms.instance.backlog.enable", "false");
        assertThat(workers.getWorkersCopy()).noneMatch(worker -> "backlog".equals(worker.getInstanceName()));
        configuration.setPropertyAndNotify("outSms.instance.backlog.enable", "true");
        assertThat(((StandardMessage) worker("backlog").getMsgQueue().poll()).serial).isEqualTo("backlog");
    }

    private void enablePostgresqlWorker(String name) {
        String prefix = "outSms.instance." + name + ".";
        configuration.setPropertyAndNotify(prefix + "type", "forward");
        configuration.setPropertyAndNotify(prefix + "queue.backend", "postgresql");
        configuration.setPropertyAndNotify(prefix + "pause", "true");
        configuration.setPropertyAndNotify(prefix + "enable", "true");
    }

    private AbstractOutWorker worker(String name) {
        return workers.getWorkersCopy().stream().filter(worker -> name.equals(worker.getInstanceName())).findFirst().orElseThrow();
    }

    private static StandardMessage message(String sourceId) {
        var message = new StandardMessage();
        message.serial = sourceId;
        return message;
    }
}
