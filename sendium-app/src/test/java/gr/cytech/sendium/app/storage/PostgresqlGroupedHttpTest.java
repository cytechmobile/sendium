package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.core.http.KannelResource;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundDlrPolicy;
import gr.cytech.sendium.core.storage.pending.PendingRecordCodec;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.postgresql.ds.PGSimpleDataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlGroupedHttpTest {
    private static final PostgresqlPendingTestSupport DATABASE = new PostgresqlPendingTestSupport();
    @RegisterExtension
    static final QuarkusExtensionTest APP = DATABASE.configure(new QuarkusExtensionTest()
            .withApplicationRoot(archive -> archive.addClasses(StandaloneOutboundPipeline.class,
                    StandaloneOutboundPipeline.LifecycleRouting.class, StandaloneMessageSnapshot.class,
                    StandaloneMessageStorage.class, MessageStorageProfile.class, MessageStorageReadiness.class, KannelResource.class,
                    StandaloneOutboundPipelineTest.Beans.class, StandaloneOutboundPipelineTest.Providers.class,
                    MessageLifecycleHttpTest.Credentials.class, PostgresqlPendingTestSupport.class,
                    GatedAssembly.class, GatedSource.class))
            .overrideConfigKey("quarkus.arc.exclude-dependency.core.group-id", "gr.cytech")
            .overrideConfigKey("quarkus.arc.exclude-dependency.core.artifact-id", "sendium-core")
            .overrideConfigKey("sendium.dlr.persistence.enabled", "false")
            .overrideConfigKey("sendium.message.pending.capacity", "2")
            .overrideConfigKey("quarkus.http.test-port", "0"));

    @TestHTTPResource("/sendsms") URI endpoint;
    @Inject GatedAssembly gate;
    @Inject StandaloneOutboundPipelineTest.Providers providers;
    @Inject @DataSource("sendium") AgroalDataSource source;

    @Test
    void httpAcceptanceWaitsForCommit() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            try {
                var request = HttpRequest.newBuilder(URI.create(endpoint +
                        "?username=http-user&password=secret&from=Sender&to=306900000001&text=Commit-gated"))
                        .timeout(Duration.ofSeconds(10)).GET().build();
                gate.block.set(true);
                var response = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                assertThat(gate.committing.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(response.isDone()).isFalse();
                assertThat(retained()).isZero();
                assertThat(providers.calls.get()).isZero();

                gate.proceed.countDown();
                var accepted = response.get(5, TimeUnit.SECONDS);
                assertThat(accepted.statusCode()).isEqualTo(202);
                try (var connection = source.getConnection();
                     var statement = connection.prepareStatement("SELECT payload FROM sendium.message_source WHERE source_id = ?")) {
                    statement.setObject(1, UUID.fromString(accepted.body()));
                    try (var row = statement.executeQuery()) {
                        assertThat(row.next()).isTrue();
                        assertThat(new PendingRecordCodec().decode(row.getBytes(1)).message().restore().body).isEqualTo("Commit-gated");
                    }
                }
                assertThat(providers.submitted.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(providers.message.serial).isEqualTo(accepted.body());
            } finally {
                gate.proceed.countDown();
                providers.handoff.complete(null);
            }
        }
    }

    private int retained() throws SQLException {
        try (var connection = source.getConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT count(*) FROM sendium.message_source")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    /** Replace only datasource access; all assembly, routing and HTTP admission remain production code. */
    @Singleton
    public static class GatedAssembly {
        final AtomicBoolean block = new AtomicBoolean();
        final CountDownLatch committing = new CountDownLatch(1);
        final CountDownLatch proceed = new CountDownLatch(1);

        @Produces
        @Singleton
        OutboundCoordinator<StandardMessage> coordinator(MessageStorageProfile profile, Config config, MeterRegistry metrics,
                                                         @DataSource("sendium") AgroalDataSource source) {
            return StandaloneOutboundPipeline.coordinator(profile, config, metrics, OutboundDlrPolicy.UNRESTRICTED,
                    new GatedSource(source, this));
        }
    }

    public static class GatedSource extends PGSimpleDataSource {
        private final javax.sql.DataSource delegate;
        private final GatedAssembly gate;

        public GatedSource(javax.sql.DataSource delegate, GatedAssembly gate) {
            this.delegate = delegate;
            this.gate = gate;
        }

        @Override
        public Connection getConnection() throws SQLException {
            var real = delegate.getConnection();
            var admission = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("prepareStatement") && args[0].toString().contains("INSERT INTO sendium.message_source")) {
                            admission.set(true);
                        }
                        if (method.getName().equals("rollback")) {
                            admission.set(false);
                        }
                        if (method.getName().equals("commit") && admission.getAndSet(false) && gate.block.compareAndSet(true, false)) {
                            gate.committing.countDown();
                            if (!gate.proceed.await(10, TimeUnit.SECONDS)) {
                                throw new SQLTransientConnectionException("injected HTTP admission commit gate timeout");
                            }
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
        }
    }
}
