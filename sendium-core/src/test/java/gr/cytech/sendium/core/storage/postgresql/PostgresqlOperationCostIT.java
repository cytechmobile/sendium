package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundWork.Assignment;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.Routed;
import gr.cytech.sendium.core.outbound.OutboundWork.Selected;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.CAPACITY_EXCEEDED;
import static org.assertj.core.api.Assertions.assertThat;

/** Deterministic operation counts; elapsed times are advisory and exclude provider/DLR network work. */
class PostgresqlOperationCostIT extends PostgresqlStorageITSupport {
    private static final int SOURCE_COUNT = 100;
    private static final Path EVIDENCE = Path.of("target", "postgresql-qualification", "operation-cost");

    @Test
    void countsJdbcCallsWithoutChangingTransactionResults() throws Exception {
        var counter = configure(new JdbcOperationCounter());
        try (var connection = counter.getConnection()) {
            // Fixture setup is deliberately outside the observer, like migrations and verification reads.
            try (var setup = connection.unwrap(Connection.class).createStatement()) {
                setup.execute("CREATE TEMP TABLE observed_values (value INTEGER)");
            }
            connection.setAutoCommit(false);
            try (var query = connection.prepareStatement("SELECT 42"); var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(42);
            }
            try (var insert = connection.prepareStatement("INSERT INTO observed_values VALUES (?)")) {
                insert.setInt(1, -1);
                insert.addBatch();
                insert.clearBatch();
                for (int value : new int[]{1, 2}) {
                    insert.setInt(1, value);
                    insert.addBatch();
                }
                assertThat(insert.executeBatch()).containsExactly(1, 1);
            }
            connection.commit();
            try (var update = connection.prepareStatement("UPDATE observed_values SET value = 99 WHERE value = 2")) {
                assertThat(update.executeUpdate()).isOne();
            }
            try (var statement = connection.createStatement()) {
                assertThat(statement.execute("SELECT 7")).isTrue();
            }
            connection.rollback();
            try (var check = connection.unwrap(Connection.class).createStatement();
                 var row = check.executeQuery("SELECT sum(value) FROM observed_values")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(3);
            }
        }
        var counts = counter.snapshot();
        assertThat(counts.queries()).isOne();
        assertThat(counts.updates()).isOne();
        assertThat(counts.executions()).isOne();
        assertThat(counts.batches()).isOne();
        assertThat(counts.batchEntries()).isEqualTo(2);
        assertThat(counts.sqlCalls()).isEqualTo(4);
        assertThat(counts.commits()).isOne();
        assertThat(counts.rollbacks()).isOne();
        assertThat(counts.connections()).isOne();
        assertThat(counts.jdbcNanos()).isPositive();
    }

    @Test
    void readySelectedTakesAvoidDatabase() throws Exception {
        var counter = configure(new JdbcOperationCounter());
        try (var pending = new PostgresqlPendingMessageStore(counter, 1000);
             var selected = new PostgresqlSelectedRouterStore(pending, 1000)) {
            pending.open();
            selected.open();
            for (int index = 0; index < SOURCE_COUNT; index++) {
                var source = source();
                pending.admit(source, message(source, "selected-ready"));
            }
            assertThat(selected.selectToRouter(SOURCE_COUNT)).isEqualTo(SOURCE_COUNT);
            var before = counter.snapshot();
            var taken = new ArrayList<Selected<StandardMessage>>();
            for (int index = 0; index < SOURCE_COUNT; index++) {
                taken.add(selected.take(Duration.ZERO).orElseThrow());
            }
            var costs = counter.snapshot().since(before);
            assertThat(taken.stream().map(Selected::id)).doesNotHaveDuplicates();
            assertThat(costs.sqlCalls()).as("SQL executions while selected runtime work is ready").isZero();
            assertThat(costs.commits()).as("commits while selected runtime work is ready").isZero();
        }
    }

    @Test
    void readyRoutedTakesAvoidDatabase() throws Exception {
        var counter = configure(new JdbcOperationCounter());
        try (var pending = new PostgresqlPendingMessageStore(counter, 4);
             var routed = new PostgresqlRoutedWorkStore(pending, 4, 2)) {
            pending.open();
            routed.open();
            var first = routed.record(PostgresqlRoutedRecoveryIT.admit(pending, "first"));
            var second = routed.record(PostgresqlRoutedRecoveryIT.admit(pending, "second"));
            assertThat(routed.take("provider", Duration.ZERO).orElseThrow().id()).isEqualTo(first.id());
            var completed = routed.complete(first.id());
            pending.complete(completed.sources());
            routed.forget(completed.selection());
            var later = routed.record(PostgresqlRoutedRecoveryIT.admit(pending, "later"));

            var before = counter.snapshot();
            assertThat(routed.take("provider", Duration.ZERO).orElseThrow().id()).isEqualTo(second.id());
            var costs = counter.snapshot().since(before);
            assertThat(costs.sqlCalls()).as("SQL executions while destination runtime work is ready").isZero();
            assertThat(costs.commits()).as("commits while destination runtime work is ready").isZero();
            // Exhausting the ready queue must still discover work published since the last refill.
            assertThat(routed.take("provider", Duration.ZERO).orElseThrow().id()).isEqualTo(later.id());
        }
    }

    @Test
    void selectionLookupsAreBoundedPerWindow() throws Exception {
        var small = selectionWindowCosts(10);
        var large = selectionWindowCosts(100);
        assertThat(large.queries()).as("selection lookups must not grow with each source").isEqualTo(small.queries());
        assertThat(large.queries()).isLessThanOrEqualTo(5);
        assertThat(small.batches()).isOne();
        assertThat(small.batchEntries()).isEqualTo(10);
        assertThat(large.batches()).isOne();
        assertThat(large.batchEntries()).isEqualTo(100);
    }

    private static JdbcOperationCounter.Counts selectionWindowCosts(int size) throws Exception {
        var counter = configure(new JdbcOperationCounter());
        try (var pending = new PostgresqlPendingMessageStore(counter, 1000);
             var selected = new PostgresqlSelectedRouterStore(pending, 1000)) {
            pending.open();
            selected.open();
            var sources = new HashSet<SourceId>();
            for (int index = 0; index < size; index++) {
                var source = source();
                sources.add(source);
                pending.admit(source, message(source, "selection-cost"));
            }
            var before = counter.snapshot();
            long started = System.nanoTime();
            assertThat(selected.selectToRouter(size)).isEqualTo(size);
            long elapsed = System.nanoTime() - started;
            var costs = counter.snapshot().since(before);
            pending.complete(sources);
            writeEvidence("selection-" + size + ".tsv", Map.of("selection", new Observation(costs, elapsed)), size);
            return costs;
        }
    }

    @Test
    void routedLookupsAreBoundedPerWindow() throws Exception {
        var small = routedWindowCosts(10);
        var large = routedWindowCosts(100);
        assertThat(large.queries()).as("routed lookups must not grow with each candidate").isEqualTo(small.queries());
        assertThat(large.queries()).isLessThanOrEqualTo(2);
        assertThat(small.batches()).isOne();
        assertThat(small.batchEntries()).isEqualTo(10);
        assertThat(large.batches()).isOne();
        assertThat(large.batchEntries()).isEqualTo(100);
    }

    private static JdbcOperationCounter.Counts routedWindowCosts(int size) throws Exception {
        var counter = configure(new JdbcOperationCounter());
        try (var pending = new PostgresqlPendingMessageStore(counter, 1000);
             var routed = new PostgresqlRoutedWorkStore(pending, 1000, size)) {
            pending.open();
            routed.open();
            for (int index = 0; index < size; index++) {
                routed.record(PostgresqlRoutedRecoveryIT.admit(pending, "routed-cost"));
            }
            var before = counter.snapshot();
            long started = System.nanoTime();
            var first = routed.take("provider", Duration.ZERO).orElseThrow();
            long elapsed = System.nanoTime() - started;
            var costs = counter.snapshot().since(before);
            for (int index = 0; index < size; index++) {
                var item = index == 0 ? first : routed.take("provider", Duration.ZERO).orElseThrow();
                var completed = routed.complete(item.id());
                pending.complete(completed.sources());
                routed.forget(completed.selection());
            }
            writeEvidence("routed-" + size + ".tsv", Map.of("routed_prefetch", new Observation(costs, elapsed)), size);
            return costs;
        }
    }

    @Test
    void admissionCostsAreBoundedPerGroup() throws Exception {
        var small = admissionGroupCosts(10);
        var large = admissionGroupCosts(100);
        assertThat(large.queries()).isEqualTo(small.queries()).isEqualTo(2);
        assertThat(large.batches()).isEqualTo(small.batches()).isEqualTo(3);
        assertThat(large.sqlCalls()).isEqualTo(5);
        assertThat(small.batchEntries()).isEqualTo(30);
        assertThat(large.batchEntries()).isEqualTo(300);
        assertThat(small.commits()).isOne();
        assertThat(large.commits()).isOne();
        assertThat(large.connections()).isZero();
        assertThat(large.rollbacks()).isZero();
    }

    private static JdbcOperationCounter.Counts admissionGroupCosts(int size) throws Exception {
        var counter = configure(new JdbcOperationCounter());
        try (var pending = new PostgresqlPendingMessageStore(counter, 1000)) {
            pending.open();
            var requests = new ArrayList<PostgresqlAdmissionBatch.Request>();
            for (int index = 0; index < size; index++) {
                var source = source();
                requests.add(new PostgresqlAdmissionBatch.Request(source, message(source, "group-cost"), false));
            }
            var before = counter.snapshot();
            long started = System.nanoTime();
            var outcomes = PostgresqlAdmissionBatch.admit(pending, requests);
            long elapsed = System.nanoTime() - started;
            var costs = counter.snapshot().since(before);
            assertThat(outcomes).hasSize(size).allSatisfy(outcome -> assertThat(outcome.failure()).isNull());
            writeEvidence("admission-group-" + size + ".tsv", Map.of("admission", new Observation(costs, elapsed)), size);
            pending.complete(requests.stream().map(PostgresqlAdmissionBatch.Request::source).collect(Collectors.toSet()));
            return costs;
        }
    }

    @Test
    void terminalCleanupUsesOneCommit() throws Exception {
        var counter = configure(new JdbcOperationCounter());
        try (var pending = new PostgresqlPendingMessageStore(counter, 1000);
             var selected = new PostgresqlSelectedRouterStore(pending, 1000);
             var routed = new PostgresqlRoutedWorkStore(pending, 1000, SOURCE_COUNT);
             var coordinator = new DefaultOutboundCoordinator<StandardMessage>(pending, selected, routed)) {
            coordinator.start();
            for (int index = 0; index < SOURCE_COUNT; index++) {
                var source = source();
                coordinator.accept(source, message(source, "cleanup-cost"));
            }
            assertThat(coordinator.selectToRouter(SOURCE_COUNT)).isEqualTo(SOURCE_COUNT);
            for (int index = 0; index < SOURCE_COUNT; index++) {
                var item = coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                coordinator.recordToRouted(item, new Destination<>("cost-provider", item.message()));
            }
            var work = new ArrayList<Routed<StandardMessage>>();
            for (int index = 0; index < SOURCE_COUNT; index++) {
                work.add(coordinator.takeFromRouted("cost-provider", Duration.ZERO).orElseThrow());
            }
            // Stop unrelated recovery polling before counting the real coordinator cleanup path.
            coordinator.beginShutdown();
            var before = counter.snapshot();
            long started = System.nanoTime();
            for (var item : work) {
                coordinator.complete(item.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
            }
            long elapsed = System.nanoTime() - started;
            var costs = counter.snapshot().since(before);
            assertThat(costs.commits()).as("one cleanup commit per completed execution").isEqualTo(SOURCE_COUNT);
            assertThat(costs.connections()).isZero();
            assertThat(costs.rollbacks()).isZero();
            assertThat(count("message_source")).isZero();
            assertThat(count("message_execution")).isZero();
            writeEvidence("coordinator-cleanup-100.tsv", Map.of("terminal_cleanup",
                    new Observation(costs, elapsed)), SOURCE_COUNT);
        }
    }

    @Test
    void recordsOrdinaryLifecycleCosts() throws Exception {
        var first = ordinaryLifecycleCosts(false);
        var repeated = ordinaryLifecycleCosts(false);
        assertThat(repeated).containsOnlyKeys(first.keySet());
        first.forEach((phase, observation) -> assertThat(repeated.get(phase).counts())
                .usingRecursiveComparison().ignoringFields("jdbcNanos").isEqualTo(observation.counts()));
        writeEvidence("ordinary-100.tsv", first, SOURCE_COUNT);
    }

    @Test
    void recordsGroupedLifecycleCosts() throws Exception {
        var first = ordinaryLifecycleCosts(true);
        var repeated = ordinaryLifecycleCosts(true);
        first.forEach((phase, observation) -> assertThat(repeated.get(phase).counts())
                .usingRecursiveComparison().ignoringFields("jdbcNanos").isEqualTo(observation.counts()));
        assertThat(first.values().stream().mapToLong(phase -> phase.counts().sqlCalls()).sum()).isEqualTo(1614);
        assertThat(first.values().stream().mapToLong(phase -> phase.counts().commits()).sum()).isEqualTo(204);
        writeEvidence("ordinary-grouped-100.tsv", first, SOURCE_COUNT);
    }

    private static Map<String, Observation> ordinaryLifecycleCosts(boolean grouped) throws Exception {
        var counter = configure(new JdbcOperationCounter());
        var phases = new LinkedHashMap<String, Observation>();
        try (var pending = new PostgresqlPendingMessageStore(counter, 1000);
             var selected = new PostgresqlSelectedRouterStore(pending, 1000);
             var routed = new PostgresqlRoutedWorkStore(pending, 1000, SOURCE_COUNT)) {
            // Mirror the ordinary coordinator transitions without its periodic multipart-recovery
            // scheduler, which would otherwise add unrelated queries to individual phase counts.
            pending.open();
            selected.open();
            routed.open();
            observe(phases, counter, "admission", () -> {
                var requests = new ArrayList<PostgresqlAdmissionBatch.Request>();
                for (int index = 0; index < SOURCE_COUNT; index++) {
                    var source = source();
                    var message = message(source, "cost-fixture-private-body");
                    if (grouped) {
                        requests.add(new PostgresqlAdmissionBatch.Request(source, message, false));
                    } else {
                        pending.admit(source, message);
                    }
                }
                if (grouped) {
                    // Same bounded PostgreSQL capability as the coordinator, without its queue/poller.
                    assertThat(PostgresqlAdmissionBatch.admit(pending, requests))
                            .hasSize(SOURCE_COUNT).allSatisfy(outcome -> assertThat(outcome.failure()).isNull());
                }
            });
            observe(phases, counter, "selection", () ->
                    assertThat(selected.selectToRouter(SOURCE_COUNT)).isEqualTo(SOURCE_COUNT));
            var selections = new ArrayList<Selected<StandardMessage>>();
            observe(phases, counter, "selected_take", () -> {
                for (int index = 0; index < SOURCE_COUNT; index++) {
                    selections.add(selected.take(Duration.ZERO).orElseThrow());
                }
            });
            observe(phases, counter, "assignment", () -> {
                for (var item : selections) {
                    routed.record(new Assignment<>(item.id(), item.sources(), new Destination<>("cost-provider", item.message())));
                    selected.markRouted(item.id());
                }
            });
            var work = new ArrayList<Routed<StandardMessage>>();
            observe(phases, counter, "provider_take", () -> {
                for (int index = 0; index < SOURCE_COUNT; index++) {
                    work.add(routed.take("cost-provider", Duration.ZERO).orElseThrow());
                }
            });
            observe(phases, counter, "terminal_cleanup", () -> {
                var bySelection = selections.stream().collect(Collectors.toMap(Selected::id, item -> item));
                for (var item : work) {
                    routed.completeAndForget(item.id(), item.selection(), bySelection.get(item.selection()).sources(),
                            pending, selected);
                }
            });
            assertThat(counter.snapshot().connections()).isOne();
            assertThat(phases.get("admission").counts().commits()).isPositive();
            assertThat(phases.get("terminal_cleanup").counts().sqlCalls()).isPositive();
            assertThat(phases.values()).allSatisfy(phase -> {
                assertThat(phase.counts().rollbacks()).isZero();
                assertThat(phase.counts().connections()).isZero();
            });
            assertThat(count("message_source")).isZero();
            assertThat(count("message_execution")).isZero();
            assertThat(count("message_execution_source")).isZero();
        }
        return phases;
    }

    @Test
    void recordsCapacityRejectionCosts() throws Exception {
        var counter = configure(new JdbcOperationCounter());
        var phases = new LinkedHashMap<String, Observation>();
        try (var pending = new PostgresqlPendingMessageStore(counter, 1)) {
            pending.open();
            var accepted = source();
            pending.admit(accepted, message(accepted, "retained-private-body"));
            observe(phases, counter, "capacity_rejection", () -> {
                for (int index = 0; index < SOURCE_COUNT; index++) {
                    var rejected = source();
                    assertReason(() -> pending.admit(rejected, message(rejected, "rejected-private-body")), CAPACITY_EXCEEDED);
                }
            });
            observe(phases, counter, "duplicate_at_capacity", () -> {
                for (int index = 0; index < SOURCE_COUNT; index++) {
                    assertThat(pending.admit(accepted, message(accepted, "ignored-replay-body"))).isEqualTo(accepted);
                }
            });
            assertThat(pending.find(accepted).orElseThrow().body).isEqualTo("retained-private-body");
            assertThat(count("message_source")).isOne();
        }
        writeEvidence("capacity-100.tsv", phases, SOURCE_COUNT);
    }

    @Test
    void evidenceContainsOnlyAggregateFields() {
        var counts = new JdbcOperationCounter.Counts(1, 2, 3, 4, 5, 6, 7, 8, 9);
        String evidence = evidence(Map.of("admission", new Observation(counts, 10)), SOURCE_COUNT);
        assertThat(evidence).isEqualTo("""
                phase\tsources\tsqlCalls\tqueries\tupdates\texecutions\tbatches\tbatchEntries\tcommits\trollbacks\tconnections\tjdbcNanos\telapsedNanos
                admission\t100\t10\t1\t2\t3\t4\t5\t6\t7\t8\t9\t10
                """);
    }

    private static void observe(Map<String, Observation> phases, JdbcOperationCounter counter,
                                String phase, CheckedAction action) throws Exception {
        var previous = counter.snapshot();
        long started = System.nanoTime();
        action.run();
        phases.put(phase, new Observation(counter.snapshot().since(previous), System.nanoTime() - started));
    }

    private static void writeEvidence(String name, Map<String, Observation> phases, int sources) throws Exception {
        Files.createDirectories(EVIDENCE);
        String report = evidence(phases, sources);
        Files.writeString(EVIDENCE.resolve(name), report);
        System.out.println("postgresqlCost|success|fixture:" + name + "\n" + report);
    }

    private static String evidence(Map<String, Observation> phases, int sources) {
        var report = new StringBuilder("phase\tsources\tsqlCalls\tqueries\tupdates\texecutions\tbatches\tbatchEntries" +
                "\tcommits\trollbacks\tconnections\tjdbcNanos\telapsedNanos\n");
        phases.forEach((phase, observation) -> {
            var counts = observation.counts();
            report.append(phase).append('\t').append(sources).append('\t').append(counts.sqlCalls())
                    .append('\t').append(counts.queries()).append('\t').append(counts.updates())
                    .append('\t').append(counts.executions()).append('\t').append(counts.batches())
                    .append('\t').append(counts.batchEntries()).append('\t').append(counts.commits())
                    .append('\t').append(counts.rollbacks()).append('\t').append(counts.connections())
                    .append('\t').append(counts.jdbcNanos()).append('\t').append(observation.elapsedNanos()).append('\n');
        });
        return report.toString();
    }

    private record Observation(JdbcOperationCounter.Counts counts, long elapsedNanos) { }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }
}
