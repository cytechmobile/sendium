package gr.cytech.sendium.performance;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BenchmarkTargetTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void absentTargetPreservesSendiumAndUnknownOrNullTargetsAreRejected() throws Exception {
        assertEquals(BenchmarkTarget.SENDIUM, BenchmarkTarget.from(mapper.readTree("{}")));
        for (String value : List.of("null", "\"other\"", "3", "\"Kannel\"")) {
            assertThrows(IllegalArgumentException.class,
                    () -> BenchmarkTarget.from(mapper.readTree("{\"benchmarkTarget\":" + value + "}")));
        }
    }

    @Test
    void readinessRequiresActualTargetWireSemanticsAndSendiumStorageHealth() throws Exception {
        assertTrue(BenchmarkTarget.KANNEL.ready(403, "Authorization failed for sendsms\n", mapper, "postgresql"));
        assertFalse(BenchmarkTarget.KANNEL.ready(403, "Forbidden", mapper, "postgresql"));
        assertFalse(BenchmarkTarget.KANNEL.ready(200, "Authorization failed for sendsms", mapper, "postgresql"));
        String healthy = """
                {"status":"UP","checks":[{"name":"sendium-dlr-storage","status":"UP","data":{"backend":"postgresql"}}]}
                """;
        assertTrue(BenchmarkTarget.SENDIUM.ready(200, healthy, mapper, "postgresql"));
        assertFalse(BenchmarkTarget.SENDIUM.ready(200, healthy, mapper, "postgresql", true));
        assertFalse(BenchmarkTarget.SENDIUM.ready(200, healthy.replace("postgresql", "internal"), mapper, "postgresql"));
        assertFalse(BenchmarkTarget.SENDIUM.ready(200, "{\"status\":\"UP\"}", mapper, "postgresql"));
        assertFalse(BenchmarkTarget.SENDIUM.ready(403, "Authorization failed for sendsms", mapper, "postgresql"));
    }

    @Test
    void readinessRequiresTheSelectedCorrelationBackend() throws Exception {
        String health = """
                {"status":"UP","checks":[{"name":"standalone-outbound","status":"UP","data":{"correlationBackend":"%s"}}]}
                """;
        assertFalse(BenchmarkTarget.SENDIUM.ready(200, health.formatted("postgresql"), mapper, "file"));
        assertTrue(BenchmarkTarget.SENDIUM.ready(200, health.formatted("file"), mapper, "file", true));
        assertTrue(BenchmarkTarget.SENDIUM.ready(200, health.formatted("postgresql"), mapper, "postgresql"));
        assertFalse(BenchmarkTarget.SENDIUM.ready(200, health.formatted("file"), mapper, "postgresql"));
    }

    @Test
    void kannelCannotBorrowSendiumCommitHeapOrInfrastructureIdentity() {
        var context = KannelFixtures.context("identity-test");
        for (String field : List.of("runtime", "dlrStorage", "messageStore", "source")) {
            var application = context.application().deepCopy(); application.remove(field);
            assertThrows(IllegalArgumentException.class, () -> new ResultReport.Context(context.provenance(),
                    application, context.infrastructure(), List.of()));
        }
        var application = context.application().deepCopy(); application.withArray("jvmArguments").add("-Xmx512m");
        assertThrows(IllegalArgumentException.class, () -> new ResultReport.Context(context.provenance(),
                application, context.infrastructure(), List.of()));
        var infrastructure = context.infrastructure().deepCopy(); infrastructure.putObject("sendium");
        assertThrows(IllegalArgumentException.class, () -> new ResultReport.Context(context.provenance(),
                context.application(), infrastructure, List.of()));
        var provenance = new ResultReport.Provenance("test", "a".repeat(40), "b".repeat(40), null, "test", List.of());
        assertThrows(IllegalArgumentException.class, () -> new ResultReport.Context(provenance,
                context.application(), context.infrastructure(), List.of()));
        var sendium = mapper.createObjectNode().put("dlrStorage", "postgresql");
        sendium.putArray("jvmArguments"); sendium.putObject("connections");
        assertThrows(IllegalArgumentException.class, () -> new ResultReport.Context(context.provenance(),
                sendium, context.infrastructure(), List.of()));
    }

    @Test
    void memoryReadinessCannotAcceptAnotherDlrBackend() throws Exception {
        String health = """
                {"status":"UP","checks":[{"name":"sendium-dlr-storage","status":"UP","data":{"backend":"%s"}}]}
                """;
        for (String backend : List.of("postgresql", "file", "disabled")) {
            assertFalse(BenchmarkTarget.SENDIUM.ready(200, health.formatted(backend), mapper, "memory"));
        }
        assertTrue(BenchmarkTarget.SENDIUM.ready(200, health.formatted("memory"), mapper, "memory"));
        assertFalse(BenchmarkTarget.SENDIUM.ready(503, health.formatted("memory"), mapper, "memory"));
    }

    @Test
    void postgresBackendRequiresExplicitProvisioningAndVerifiedTlsConfiguration() {
        var context = KannelFixtures.context("postgres-identity");
        context.application().put("dlrStorage", "postgresql");
        assertThrows(IllegalArgumentException.class, () -> new ResultReport.Context(context.provenance(),
                context.application(), context.infrastructure(), List.of()));
        context.infrastructure().withObject("/database").put("engine", "postgresql").put("provisioned", true).put("sslMode", "verify-full");
        assertDoesNotThrow(() -> new ResultReport.Context(context.provenance(), context.application(), context.infrastructure(), List.of()));
        context.infrastructure().withObject("/database").put("sslMode", "prefer");
        assertThrows(IllegalArgumentException.class, () -> new ResultReport.Context(context.provenance(),
                context.application(), context.infrastructure(), List.of()));
    }
}
