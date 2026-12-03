package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundWork.Destination;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.RoutedWorkStore;
import gr.cytech.sendium.core.storage.SelectedRouterStore;
import gr.cytech.sendium.core.storage.memory.MemoryRoutedWorkStore;
import gr.cytech.sendium.core.storage.memory.MemorySelectedRouterStore;
import gr.cytech.sendium.core.storage.pending.PendingMessageData;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.accept;
import static gr.cytech.sendium.core.storage.postgresql.PostgresqlMultipartIT.part;
import static org.assertj.core.api.Assertions.assertThat;

/** Child writers never close their coordinator: every cut is a forced process replacement. */
@Timeout(60)
class PostgresqlForcedRestartIT extends PostgresqlStorageITSupport {
    private static final SourceId SOURCE = new SourceId(UUID.fromString("a1000000-0000-0000-0000-000000000001"));
    @TempDir Path root;

    @ParameterizedTest(name = "{0}/{1}")
    @MethodSource("cuts")
    void profileCrashMatrix(String profile, Cut cut) throws Exception {
        forceWriter(profile, cut);
        boolean sourceCleanup = cut.ordinal() >= Cut.SOURCE_CLEANUP.ordinal();
        boolean terminal = profile.endsWith("postgresql") && cut.ordinal() >= Cut.TERMINAL.ordinal();
        assertThat(count("message_source")).isEqualTo(sourceCleanup ? 0 : cut == Cut.MULTIPART_PUBLICATION ? 3 : 1);
        try (var recovered = new Harness(dataSource, profile)) {
            recovered.coordinator.start();
            if (sourceCleanup || terminal) {
                assertThat(recovered.coordinator.selectToRouter(2)).isZero();
                assertThat(recovered.coordinator.takeForRouting(Duration.ZERO)).isEmpty();
                assertThat(recovered.coordinator.takeFromRouted("old-provider", Duration.ZERO)).isEmpty();
            } else if (profile.endsWith("postgresql") && cut.ordinal() >= Cut.ASSIGNMENT.ordinal()) {
                assertThat(recovered.coordinator.selectToRouter(2)).isZero();
                assertThat(recovered.coordinator.takeForRouting(Duration.ZERO)).isEmpty();
                assertThat(recovered.coordinator.takeFromRouted("new-provider", Duration.ZERO)).isEmpty();
                var work = recovered.coordinator.takeFromRouted("old-provider", Duration.ZERO).orElseThrow();
                assertThat(work.id().value().toString()).isEqualTo(Files.readString(root.resolve("work-id")));
                assertThat(work.message().body).isEqualTo("routed snapshot");
                recordEffect();
                recovered.coordinator.complete(work.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
            } else {
                boolean selectedCheckpoint = profile.startsWith("postgresql/postgresql/") && cut.ordinal() >= Cut.SELECTION.ordinal();
                assertThat(recovered.coordinator.selectToRouter(2)).isEqualTo(selectedCheckpoint ? 0 : 1);
                var selected = recovered.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                assertThat(selected.sources()).hasSize(cut == Cut.MULTIPART_PUBLICATION ? 3 : 1);
                assertThat(selected.message().body).isEqualTo(cut == Cut.MULTIPART_PUBLICATION ? "AB" : "accepted snapshot");
                if (selectedCheckpoint) {
                    assertThat(selected.id().value().toString()).isEqualTo(Files.readString(root.resolve("selection-id")));
                }
                var recorded = recovered.coordinator.recordToRouted(selected, new Destination<>("new-provider", selected.message()));
                var work = recovered.coordinator.takeFromRouted("new-provider", Duration.ZERO).orElseThrow();
                assertThat(work.id()).isEqualTo(recorded.id());
                recordEffect();
                recovered.coordinator.complete(work.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
            }
            assertThat(count("message_source")).isZero();
            assertThat(count("message_execution")).isZero();
            assertThat(count("message_execution_source")).isZero();
            assertThat(count("multipart_group")).isZero();
            assertThat(count("multipart_member")).isZero();
        }
        int effects = Files.exists(root.resolve("provider-effects")) ? Files.readAllLines(root.resolve("provider-effects")).size() : 0;
        boolean priorEffect = cut.ordinal() >= Cut.PROVIDER_AMBIGUITY.ordinal();
        int expected = (priorEffect ? 1 : 0) + (sourceCleanup || terminal ? 0 : 1);
        assertThat(effects).isEqualTo(expected);
        System.out.println("postgresqlQualification|success|case:forcedRestart|profile:" + profile +
                "|cut:" + cut + "|providerEffects:" + effects + "|remainingSources:0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"postgresql/memory/memory", "postgresql/postgresql/memory",
            "postgresql/memory/postgresql", "postgresql/postgresql/postgresql"})
    void acknowledgedGroupRecoversEverySource(String profile) throws Exception {
        forceWriter(profile, Cut.GROUP_ACCEPTANCE);
        assertThat(count("message_source")).isEqualTo(3);
        assertThat(count("message_execution")).isEqualTo(3);
        var remaining = new HashSet<>(groupedSources());
        try (var recovered = new Harness(dataSource, profile)) {
            recovered.coordinator.start();
            for (int index = 0; index < groupedSources().size(); index++) {
                assertThat(recovered.pending.find(groupedSources().get(index)).orElseThrow().body).isEqualTo("grouped-" + index);
            }
            for (int index = 0; index < 3; index++) {
                assertThat(recovered.coordinator.selectToRouter(1)).isOne();
                var selected = recovered.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                assertThat(selected.sources()).hasSize(1);
                assertThat(remaining.remove(selected.sources().iterator().next())).isTrue();
                recovered.coordinator.recordToRouted(selected, new Destination<>("new-provider", selected.message()));
                var work = recovered.coordinator.takeFromRouted("new-provider", Duration.ZERO).orElseThrow();
                recordEffect();
                recovered.coordinator.complete(work.id(), CompletableFuture.completedStage(null)).toCompletableFuture().join();
            }
            assertThat(remaining).isEmpty();
            for (String table : List.of("message_source", "message_execution", "message_execution_source", "multipart_group", "multipart_member")) {
                assertThat(count(table)).as(table).isZero();
            }
        }
        assertThat(Files.readAllLines(root.resolve("provider-effects"))).hasSize(3);
    }

    private static List<SourceId> groupedSources() {
        return List.of(SOURCE, new SourceId(UUID.fromString("a1000000-0000-0000-0000-000000000002")),
                new SourceId(UUID.fromString("a1000000-0000-0000-0000-000000000003")));
    }

    private void recordEffect() throws Exception {
        Files.writeString(root.resolve("provider-effects"), "submitted\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private void forceWriter(String profile, Cut cut) throws Exception {
        Path executable = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path arguments = root.resolve("java.args");
        Files.writeString(arguments, "-Xmx512m\n-cp\n\"" + classpath.replace("\\", "\\\\").replace("\"", "\\\"") + "\"\n");
        Path log = root.resolve("child.log");
        var child = new ProcessBuilder(executable.toString(), "@" + arguments, CrashWriter.class.getName(),
                root.toString(), profile, cut.name(), dataSource.getURL(), dataSource.getUser(), dataSource.getPassword())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!Files.exists(root.resolve("ready")) && child.isAlive() && System.nanoTime() < deadline) {
                child.waitFor(20, TimeUnit.MILLISECONDS);
            }
            assertThat(Files.exists(root.resolve("ready"))).withFailMessage("Child did not reach %s/%s:%n%s",
                    profile, cut, Files.readString(log)).isTrue();
            assertThat(child.isAlive()).isTrue();
        } finally {
            child.destroyForcibly();
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(child.exitValue()).isNotZero();
    }

    static Stream<Arguments> cuts() {
        return List.of("postgresql/memory/memory", "postgresql/postgresql/memory",
                "postgresql/memory/postgresql", "postgresql/postgresql/postgresql").stream()
                .flatMap(profile -> Stream.of(Cut.values()).filter(cut -> cut != Cut.GROUP_ACCEPTANCE)
                        .map(cut -> Arguments.of(profile, cut)));
    }

    enum Cut {
        ACCEPTANCE, MULTIPART_PUBLICATION, SELECTION, ROUTER_TAKE, ASSIGNMENT,
        PROVIDER_AMBIGUITY, HANDOFF_FAILURE, TERMINAL, SOURCE_CLEANUP, SELECTED_CLEANUP,
        GROUP_ACCEPTANCE
    }

    public static final class CrashWriter {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            Cut cut = Cut.valueOf(args[2]);
            var source = new PGSimpleDataSource();
            source.setURL(args[3]);
            source.setUser(args[4]);
            source.setPassword(args[5]);
            var harness = new Harness(source, args[1]);
            harness.coordinator.start();
            if (cut == Cut.GROUP_ACCEPTANCE) {
                try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
                    var results = new ArrayList<Future<SourceId>>();
                    for (int index = 0; index < groupedSources().size(); index++) {
                        var identity = groupedSources().get(index);
                        var message = message(identity, "grouped-" + index);
                        results.add(callers.submit(() -> harness.coordinator.accept(identity, message)));
                    }
                    for (var result : results) {
                        assertThat(result.get(5, TimeUnit.SECONDS)).isIn(groupedSources());
                    }
                }
            } else if (cut == Cut.MULTIPART_PUBLICATION) {
                var first = accept(harness.pending, part(2, 1, "A"));
                accept(harness.pending, part(2, 1, "duplicate"));
                var second = accept(harness.pending, part(2, 2, "B"));
                harness.pending.makeMultipartReady(java.util.Set.of(first.source(), second.source()));
            } else {
                harness.coordinator.accept(SOURCE, message(SOURCE, "accepted snapshot"));
                if (cut.ordinal() >= Cut.SELECTION.ordinal()) {
                    harness.coordinator.selectToRouter(1);
                    try (var connection = source.getConnection(); var statement = connection.createStatement();
                         var rows = statement.executeQuery("SELECT selection_id FROM sendium.message_execution")) {
                        rows.next();
                        Files.writeString(root.resolve("selection-id"), rows.getObject(1, UUID.class).toString());
                    }
                }
                if (cut.ordinal() >= Cut.ROUTER_TAKE.ordinal()) {
                    var selected = harness.coordinator.takeForRouting(Duration.ZERO).orElseThrow();
                    selected.message().body = "volatile routing take";
                    if (cut.ordinal() >= Cut.ASSIGNMENT.ordinal()) {
                        selected.message().body = "routed snapshot";
                        var work = harness.coordinator.recordToRouted(selected, new Destination<>("old-provider", selected.message()));
                        Files.writeString(root.resolve("work-id"), work.id().value().toString());
                        if (cut.ordinal() >= Cut.PROVIDER_AMBIGUITY.ordinal()) {
                            harness.coordinator.takeFromRouted("old-provider", Duration.ZERO).orElseThrow();
                            Files.writeString(root.resolve("provider-effects"), "submitted\n");
                            if (cut == Cut.HANDOFF_FAILURE) {
                                var failed = harness.coordinator.complete(work.id(),
                                        CompletableFuture.failedStage(new IllegalStateException("injected handoff failure")));
                                assertThat(failed.toCompletableFuture()).isCompletedExceptionally();
                            } else if (cut.ordinal() >= Cut.TERMINAL.ordinal()) {
                                // Represent successful provider processing and required handoffs, then
                                // stop between the individual storage cleanup operations.
                                var completed = harness.routed.complete(work.id());
                                if (cut.ordinal() >= Cut.SOURCE_CLEANUP.ordinal()) {
                                    harness.pending.complete(completed.sources());
                                }
                                if (cut == Cut.SELECTED_CLEANUP) {
                                    harness.selected.complete(completed.selection());
                                }
                            }
                        }
                    }
                }
            }
            Files.writeString(root.resolve("ready"), cut.name());
            new CountDownLatch(1).await();
        }
    }

    private static final class Harness implements AutoCloseable {
        private final PostgresqlPendingMessageStore pending;
        private final SelectedRouterStore<StandardMessage> selected;
        private final RoutedWorkStore<StandardMessage> routed;
        private final DefaultOutboundCoordinator<StandardMessage> coordinator;

        private Harness(PGSimpleDataSource source, String profile) {
            pending = new PostgresqlPendingMessageStore(source, 10);
            selected = profile.startsWith("postgresql/postgresql/") ?
                    new PostgresqlSelectedRouterStore(pending, 2) : new MemorySelectedRouterStore<>(pending, 2);
            routed = profile.endsWith("postgresql") ? new PostgresqlRoutedWorkStore(pending, 10, 2) :
                    new MemoryRoutedWorkStore<>(10, message -> PendingMessageData.capture(message).restore());
            coordinator = new DefaultOutboundCoordinator<>(pending, selected, routed, 2);
        }

        @Override
        public void close() {
            coordinator.close();
        }
    }
}
