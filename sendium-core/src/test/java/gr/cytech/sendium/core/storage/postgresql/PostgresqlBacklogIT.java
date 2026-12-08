package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.pending.PendingMessageData;
import gr.cytech.sendium.core.storage.pending.PendingRecordCodec;
import gr.cytech.sendium.core.storage.pending.PendingSourceRecord;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static gr.cytech.sendium.core.storage.OutboundStage.Role.ROUTED_WORK;
import static org.assertj.core.api.Assertions.assertThat;

/** Startup reconciliation is measured separately from the recurring indexed retrieval paths. */
class PostgresqlBacklogIT extends PostgresqlStorageITSupport {
    @ParameterizedTest
    @ValueSource(ints = {10_000, 100_000})
    void indexedBoundedRefill(int size) throws Exception {
        seed(size);
        Path evidence = Path.of("target", "postgresql-qualification", "backlog-" + size);
        Files.createDirectories(evidence);
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("ANALYZE sendium.message_execution");
            statement.execute("ANALYZE sendium.message_source");
            statement.execute("ANALYZE sendium.message_execution_source");
            explain(connection, evidence, "pending", PostgresqlPendingMessageStore.NEXT_READY_SQL,
                    2, PostgresqlPendingMessageStore.timestamp(Instant.now()), 25);
            var executionIds = new ArrayList<UUID>();
            var sourceIds = new ArrayList<UUID>();
            for (int index = 1; index <= 25; index++) {
                executionIds.add(new UUID(1, index * 3L));
                sourceIds.add(new UUID(0, index * 3L));
            }
            var executions = connection.createArrayOf("uuid", executionIds.toArray(UUID[]::new));
            var sources = connection.createArrayOf("uuid", sourceIds.toArray(UUID[]::new));
            try {
                explain(connection, evidence, "pending-membership", PostgresqlPendingMessageStore.EXECUTION_SOURCES_SQL, executions);
                explain(connection, evidence, "pending-payloads", PostgresqlPendingMessageStore.SOURCE_RECORDS_SQL, sources);
            } finally {
                executions.free();
                sources.free();
            }
            explain(connection, evidence, "selected", """
                    SELECT execution_id, selected_snapshot, priority FROM sendium.message_execution
                    WHERE status = 'SELECTED' AND claim_owner IS NULL
                    ORDER BY priority DESC, sequence LIMIT 25 FOR UPDATE
                    """);
            explain(connection, evidence, "routed", PostgresqlRoutedWorkStore.CANDIDATES_SQL, "eligible", 25);
        }
        var hydration = configure(new HydrationDataSource());
        try (var pending = new PostgresqlPendingMessageStore(hydration, size);
             var selected = new PostgresqlSelectedRouterStore(pending, 25);
             var routed = new PostgresqlRoutedWorkStore(pending, size, 25)) {
            long started = System.nanoTime();
            pending.open();
            long startupMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
            hydration.reset();
            var readyCount = new AtomicInteger();
            for (int batch = 0; batch < 4; batch++) {
                for (int item = 0; item < 25; item++) {
                    assertThat(pending.stageNext(Instant.now(), ignored -> readyCount.incrementAndGet())).isTrue();
                }
            }
            assertThat(pending.stageNext(Instant.now(), ignored -> { })).isFalse();
            assertThat(readyCount).hasValue(100);
            assertThat(hydration.count("payload")).isEqualTo(100);

            selected.open();
            // Four complete windows, not a capacity-sized reconstruction of the selected backlog.
            for (int batch = 0; batch < 4; batch++) {
                var taken = new java.util.ArrayList<gr.cytech.sendium.core.outbound.OutboundWork.ExecutionId>();
                for (int item = 0; item < 25; item++) {
                    taken.add(selected.take(Duration.ZERO).orElseThrow().id());
                }
                assertThat(selected.take(Duration.ZERO)).isEmpty();
                taken.forEach(selected::markRouted);
            }
            assertThat(hydration.count("selected_snapshot")).isEqualTo(100);

            routed.open();
            for (int item = 0; item < 100; item++) {
                var taken = routed.take("eligible", Duration.ZERO).orElseThrow();
                assertThat(taken.destination()).isEqualTo("eligible");
                var completed = routed.complete(taken.id());
                pending.complete(completed.sources());
                routed.forget(completed.id());
            }
            assertThat(routed.take("eligible", Duration.ZERO)).isEmpty();
            // Completion/forget inspect one retained snapshot each, in addition to the refill.
            assertThat(hydration.count("routed_snapshot")).isEqualTo(300);
            String report = "backlog=" + size + "\nlimit=25\nstartupMs=" + startupMs +
                    "\nreadyPayloads=100\nselectedSnapshots=100\nroutedSnapshotsIncludingCleanup=300\n";
            Files.writeString(evidence.resolve("hydration.txt"), report);
            System.out.println("postgresqlQualification|success|case:indexedBoundedRefill|sources:" + size +
                    "|limit:25|readyPayloads:100|selectedSnapshots:100|routedSnapshotsIncludingCleanup:300|startupMs:" + startupMs);
        }
    }

    private static void explain(Connection connection, Path evidence, String name, String sql, Object... parameters) throws Exception {
        try (var statement = connection.prepareStatement("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql)) {
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(index + 1, parameters[index]);
            }
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                String json = rows.getString(1);
                Files.writeString(evidence.resolve(name + "-plan.json"), json);
                JsonNode plan = JsonMapper.builder().build().readTree(json).get(0).required("Plan");
                assertBoundedPlan(plan);
                assertThat(plan.required("Actual Rows").intValue()).isEqualTo(25);
                if (name.equals("routed")) {
                    assertThat(plan.findValuesAsString("Index Name")).contains("message_execution_routed_idx");
                    assertThat(plan.findValuesAsString("Node Type")).doesNotContain("Sort", "Incremental Sort");
                }
            }
        }
    }

    private static void assertBoundedPlan(JsonNode node) {
        assertThat(node.required("Node Type").textValue()).isNotEqualTo("Seq Scan");
        assertThat(node.required("Actual Rows").longValue()).isLessThanOrEqualTo(100);
        if (node.has("Rows Removed by Filter")) {
            assertThat(node.required("Rows Removed by Filter").longValue()).isLessThanOrEqualTo(100);
        }
        if (node.has("Plans")) {
            for (var child : node.required("Plans")) {
                assertBoundedPlan(child);
            }
        }
    }

    /** Valid production envelopes, batched only to avoid making fixture creation the measured workload. */
    private static void seed(int size) throws Exception {
        var sourceCodec = new PendingRecordCodec();
        var snapshotCodec = new PostgresqlSelectedSnapshotCodec(ROUTED_WORK);
        try (var connection = dataSource.getConnection();
             var source = connection.prepareStatement("""
                     INSERT INTO sendium.message_source (source_id, initially_held, priority, payload) VALUES (?, FALSE, 2, ?)
                     """);
             var execution = connection.prepareStatement("""
                     INSERT INTO sendium.message_execution
                         (execution_id, priority, eligible_at, status, selected_snapshot, destination, routed_snapshot)
                     VALUES (?, 2, ?, ?, ?, ?, ?)
                     """);
             var membership = connection.prepareStatement(
                     "INSERT INTO sendium.message_execution_source (execution_id, source_id) VALUES (?, ?)")) {
            connection.setAutoCommit(false);
            int ready = 0;
            int routed = 0;
            for (int index = 1; index <= size; index++) {
                var id = new SourceId(new UUID(0, index));
                var selection = new UUID(1, index);
                var message = message(id, "qualification-" + index);
                var record = new PendingSourceRecord(id, PendingSourceRecord.Disposition.READY, PendingMessageData.capture(message));
                int stage = index % 3;
                boolean isReady = stage == 0;
                boolean isSelected = stage == 1;
                boolean eligible = isReady && ++ready <= 100;
                byte[] snapshot = isReady ? null : snapshotCodec.encode(message, java.util.Set.of(id));
                source.setObject(1, id.value());
                source.setBytes(2, sourceCodec.encode(record));
                source.addBatch();
                execution.setObject(1, selection);
                execution.setObject(2, PostgresqlPendingMessageStore.timestamp(eligible ? Instant.EPOCH : Instant.now().plusSeconds(86400)));
                execution.setString(3, isReady ? "ACCEPTED" : isSelected ? "SELECTED" : "DESTINATION_ASSIGNED");
                execution.setBytes(4, isSelected ? snapshot : null);
                execution.setString(5, stage == 2 ? ++routed <= 100 ? "eligible" : "blocked" : null);
                execution.setBytes(6, stage == 2 ? snapshot : null);
                execution.addBatch();
                membership.setObject(1, selection);
                membership.setObject(2, id.value());
                membership.addBatch();
                if (index % 500 == 0 || index == size) {
                    source.executeBatch();
                    execution.executeBatch();
                    membership.executeBatch();
                }
            }
            connection.commit();
        }
    }

    private static final class HydrationDataSource extends PGSimpleDataSource {
        private final Map<String, Integer> hydrated = new HashMap<>();

        void reset() {
            hydrated.clear();
        }

        int count(String column) {
            return hydrated.getOrDefault(column, 0);
        }

        @Override
        public Connection getConnection() throws SQLException {
            var real = super.getConnection();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        Object result = invoke(real, method, args);
                        return result instanceof PreparedStatement statement ? statement(statement) : result;
                    });
        }

        private PreparedStatement statement(PreparedStatement real) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                    (proxy, method, args) -> {
                        Object result = invoke(real, method, args);
                        return result instanceof ResultSet rows ? rows(rows) : result;
                    });
        }

        private ResultSet rows(ResultSet real) {
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                    (proxy, method, args) -> {
                        Object result = invoke(real, method, args);
                        if (method.getName().equals("getBytes") && result != null && args[0] instanceof String column) {
                            hydrated.merge(column, 1, Integer::sum);
                        }
                        return result;
                    });
        }

        private static Object invoke(Object target, java.lang.reflect.Method method, Object[] arguments) throws Throwable {
            try {
                return method.invoke(target, arguments);
            } catch (InvocationTargetException exception) {
                throw exception.getCause();
            }
        }
    }
}
