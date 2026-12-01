package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.core.http.KannelResource;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundCoordinator;
import gr.cytech.sendium.core.queue.InMemoryQueueProvider;
import gr.cytech.sendium.core.storage.pending.PendingRecordCodec;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlPendingMessageStore;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlPendingHttpTest {
    private static final PostgresqlPendingTestSupport DATABASE = new PostgresqlPendingTestSupport();
    @RegisterExtension
    static final QuarkusExtensionTest APP = DATABASE.configure(new QuarkusExtensionTest()
            .withApplicationRoot(archive -> archive.addClasses(StandaloneOutboundPipeline.class,
                    StandaloneOutboundPipeline.LifecycleRouting.class, StandaloneMessageSnapshot.class,
                    StandaloneMessageStorage.class, MessageStorageProfile.class, MessageStorageReadiness.class, KannelResource.class,
                    StandaloneOutboundPipelineTest.Beans.class, StandaloneOutboundPipelineTest.Providers.class,
                    MessageLifecycleHttpTest.Credentials.class, PostgresqlPendingTestSupport.class))
            .overrideConfigKey("quarkus.arc.exclude-dependency.core.group-id", "gr.cytech")
            .overrideConfigKey("quarkus.arc.exclude-dependency.core.artifact-id", "sendium-core")
            .overrideConfigKey("sendium.dlr.persistence.enabled", "false")
            .overrideConfigKey("sendium.message.pending.capacity", "1")
            .overrideConfigKey("quarkus.http.test-port", "0"));

    @TestHTTPResource("/sendsms") URI endpoint;
    @Inject OutboundCoordinator<StandardMessage> coordinator;
    @Inject StandaloneOutboundPipelineTest.Providers providers;
    @Inject InMemoryQueueProvider legacy;
    @Inject MeterRegistry metrics;
    @Inject @DataSource("sendium") AgroalDataSource source;

    @Test
    void successRequiresCommittedSource() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            var health = HttpRequest.newBuilder(endpoint.resolve("/q/health/ready")).GET().build();
            assertThat(client.send(health, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            var request = HttpRequest.newBuilder(URI.create(endpoint +
                    "?username=http-user&password=secret&from=Sender&to=306900000001&text=Hello"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(202);
            try (var connection = source.getConnection();
                 var statement = connection.prepareStatement("SELECT payload FROM sendium.message_source WHERE source_id = ?")) {
                statement.setObject(1, UUID.fromString(response.body()));
                try (var row = statement.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(new PendingRecordCodec().decode(row.getBytes(1)).message().restore().body).isEqualTo("Hello");
                }
            }
            assertThat(providers.submitted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(providers.message.serial).isEqualTo(response.body());
            assertThat(retained()).isOne();
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(503);
            assertThat(legacy.getRouterQueue().isEmpty()).isTrue();
            providers.handoff.complete(null);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (retained() != 0 && System.nanoTime() < deadline) {
                TimeUnit.MILLISECONDS.sleep(20);
            }
            assertThat(retained()).isZero();
            // Both the accepted batch and the capacity-rejected batch commit ordered per-request outcomes.
            assertThat(metrics.get(PostgresqlPendingMessageStore.OPERATION_METRIC).tag("backend", "postgresql")
                    .tag("operation", "admit_batch").tag("outcome", "success").timer().count()).isEqualTo(2);
            // A real PostgreSQL transaction failure must not produce an HTTP acknowledgement or a memory fallback.
            try (var connection = source.getConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                        CREATE FUNCTION sendium.reject_source() RETURNS trigger LANGUAGE plpgsql AS
                        $$ BEGIN RAISE EXCEPTION 'injected admission failure'; END $$;
                        CREATE TRIGGER reject_source BEFORE INSERT ON sendium.message_source
                        FOR EACH ROW EXECUTE FUNCTION sendium.reject_source()
                        """);
            }
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(503);
            assertThat(retained()).isZero();
            assertThat(client.send(health, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(503);
        } finally {
            providers.handoff.complete(null);
        }
    }

    private int retained() throws Exception {
        try (var connection = source.getConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT count(*) FROM sendium.message_source")) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
