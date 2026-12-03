package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.smpp.client.CoordinatedSmppSubmission;
import gr.cytech.sendium.core.worker.ManagedDlrStorage;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

abstract class PostgresqlPendingDlrModesTest {
    @Inject OutboundCoordinator<StandardMessage> coordinator;
    @Inject ManagedDlrStorage dlr;
    @Inject Config config;
    @Inject MeterRegistry metrics;
    @Inject @DataSource("sendium") AgroalDataSource source;
    @Inject StandaloneOutboundPipelineTest.Providers providers;

    static QuarkusExtensionTest application(String backend) {
        var database = new PostgresqlPendingTestSupport();
        var application = database.configure(new QuarkusExtensionTest()
                .withApplicationRoot(archive -> archive.addClasses(StandaloneOutboundPipeline.class,
                        StandaloneOutboundPipeline.LifecycleRouting.class, StandaloneMessageSnapshot.class,
                        StandaloneMessageStorage.class, MessageStorageProfile.class, MessageStorageReadiness.class,
                        StandaloneOutboundPipelineTest.Beans.class, StandaloneOutboundPipelineTest.Providers.class,
                        MessageLifecycleHttpTest.Credentials.class, ManagedDlrStorage.class,
                        PostgresqlPendingTestSupport.class, PostgresqlPendingDlrModesTest.class))
                .overrideConfigKey("quarkus.arc.exclude-dependency.core.group-id", "gr.cytech")
                .overrideConfigKey("quarkus.arc.exclude-dependency.core.artifact-id", "sendium-core")
                .overrideConfigKey("sendium.dlr.persistence.enabled", "true")
                .overrideConfigKey("sendium.dlr.storage.backend", backend)
                .overrideConfigKey("quarkus.http.test-port", "0"));
        if ("file".equals(backend)) {
            try {
                application.overrideConfigKey("sendium.dlr.storage.file.path", Files.createTempDirectory("postgresql-pending-file-dlr-").toString());
            } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }
        return application;
    }

    @Test
    @SuppressWarnings("unchecked")
    void nonPostgresqlDlrDoesNotDisableDurablePendingStorage() throws Exception {
        try {
            // Restricted DLR policies use the preparation-callback overload, unlike the unrestricted
            // HTTP fixture. Execute that callback before completing the test provider submission.
            when(providers.worker.submitPrepared(any(), any(), anyBoolean(), any())).thenAnswer(invocation -> {
                StandardMessage accepted = invocation.getArgument(0);
                Consumer<StandardMessage> preparation = invocation.getArgument(3);
                preparation.accept(accepted);
                providers.message = accepted;
                providers.calls.incrementAndGet();
                var submission = mock(CoordinatedSmppSubmission.class);
                when(submission.completion()).thenReturn(providers.handoff);
                providers.submitted.countDown();
                return submission;
            });
            assertThat(metrics.get("sendium.dlr.storage.selected")
                    .tag("backend", config.getValue("sendium.dlr.storage.backend", String.class)).gauge().value()).isEqualTo(1);
            assertThat(coordinator.enforcesDlrPolicy(dlr.outboundDlrPolicy())).isTrue();
            assertThat(coordinator.isReady()).isTrue();
            var message = new StandardMessage();
            var id = new SourceId(UUID.randomUUID());
            message.serial = id.value().toString();
            message.body = "no receipt requested";
            coordinator.accept(id, message);
            assertThat(providers.submitted.await(5, TimeUnit.SECONDS)).isTrue();
            try (var connection = source.getConnection(); var statement = connection.prepareStatement(
                    "SELECT count(*) FROM sendium.message_source WHERE source_id = ?")) {
                statement.setObject(1, id.value());
                try (var row = statement.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getInt(1)).isOne();
                }
            }
        } finally {
            providers.handoff.complete(null);
        }
    }
}
