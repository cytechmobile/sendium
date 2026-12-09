package gr.cytech.sendium.app.storage;

import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundCoordinator;
import gr.cytech.sendium.core.outbound.OutboundDlrPolicy;
import gr.cytech.sendium.core.outbound.OutboundWork.ExecutionId;
import gr.cytech.sendium.core.storage.OutboundStage;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import gr.cytech.sendium.core.storage.PendingMessageStore;
import gr.cytech.sendium.core.storage.RoutedWorkStore;
import gr.cytech.sendium.core.storage.SelectedRouterStore;
import gr.cytech.sendium.core.storage.file.FilePendingMessageStore;
import gr.cytech.sendium.core.storage.file.FileRoutedWorkStore;
import gr.cytech.sendium.core.storage.file.FileSelectedRouterStore;
import gr.cytech.sendium.core.storage.memory.MemoryPendingMessageStore;
import gr.cytech.sendium.core.storage.memory.MemoryRoutedWorkStore;
import gr.cytech.sendium.core.storage.memory.MemorySelectedRouterStore;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlPendingMessageStore;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlRoutedWorkStore;
import gr.cytech.sendium.core.storage.postgresql.PostgresqlSelectedRouterStore;
import gr.cytech.sendium.core.worker.ManagedDlrStorage;
import gr.cytech.sendium.core.worker.OutboundProvider;
import gr.cytech.sendium.external.filter.FilterException;
import gr.cytech.sendium.routing.AbstractRoutingManager;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
import gr.cytech.sendium.routing.RoutingLookupResult;
import gr.cytech.sendium.routing.StandardOutboundDispatch;
import gr.cytech.sendium.routing.StandardRoutingManager;
import gr.cytech.sendium.util.MessageTrace;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.DefaultBean;
import io.quarkus.arc.InjectableInstance;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.enterprise.inject.Vetoed;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.interceptor.Interceptor;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Standalone-only assembly; importing sendium-core never starts these processors. */
@ApplicationScoped
@Readiness
public class StandaloneOutboundPipeline implements HealthCheck {
    private static final Logger logger = LoggerFactory.getLogger(StandaloneOutboundPipeline.class);
    @Inject Instance<OutboundCoordinator<StandardMessage>> coordinators;
    @Inject Instance<ManagedDlrStorage> dlrStorages;
    OutboundCoordinator<StandardMessage> coordinator;
    @Inject StandardRoutingManager routing;
    @Inject OutgoingWorkerManager workers;
    @Inject Config config;
    @Inject SendiumConfigurationHandler configuration;
    private StandardOutboundDispatch dispatch;
    private ScheduledExecutorService processors;
    private int batchSize;
    private final Object schedulingLock = new Object();
    private boolean stopping;
    private String processorFailure;
    private final Map<ExecutionId, StandardOutboundDispatch.ProviderExecution> executions = new ConcurrentHashMap<>();

    // Resolving profile validates the configured backends before constructing or starting any stage.
    @Produces
    @Singleton
    @DefaultBean
    static OutboundCoordinator<StandardMessage> coordinator(MessageStorageProfile profile, Config config, MeterRegistry metrics,
                                                            Instance<ManagedDlrStorage> dlrStorages,
                                                            @DataSource("sendium") InjectableInstance<AgroalDataSource> sources) {
        javax.sql.DataSource source = null;
        if ("postgresql".equals(profile.pending())) {
            if (!sources.getHandle().getBean().isActive() ||
                    !config.getOptionalValue("quarkus.flyway.sendium.active", Boolean.class).orElse(false) ||
                    !config.getOptionalValue("quarkus.flyway.sendium.migrate-at-start", Boolean.class).orElse(false)) {
                throw new IllegalStateException("pendingConfiguration|error|backend:postgresql" +
                        "|reason:sharedDatasourceOrMigrationInactive|datasource:sendium|fallback:none");
            }
            source = sources.get();
        }
        return coordinator(profile, config, metrics, selectedDlrPolicy(config, dlrStorages), source);
    }

    static OutboundCoordinator<StandardMessage> coordinator(MessageStorageProfile profile, Config config, MeterRegistry metrics) {
        return coordinator(profile, config, metrics, selectedDlrPolicy(config, null));
    }

    static OutboundCoordinator<StandardMessage> coordinator(MessageStorageProfile profile, Config config, MeterRegistry metrics,
                                                            OutboundDlrPolicy policy) {
        return coordinator(profile, config, metrics, policy, null);
    }

    static OutboundCoordinator<StandardMessage> coordinator(MessageStorageProfile profile, Config config, MeterRegistry metrics,
                                                            OutboundDlrPolicy policy, javax.sql.DataSource source) {
        int sourceCapacity = positive(config, "pending.capacity", 10000);
        int recoveryBatchSize = positive(config, "selection-batch-size", 100);
        int routerCapacity = positive(config, "router-queue.capacity", 1000);
        PendingMessageStore<StandardMessage> pending;
        SelectedRouterStore<StandardMessage> selected;
        if ("file".equals(profile.pending())) {
            var filePending = new FilePendingMessageStore(pendingPath(config), sourceCapacity, Clock.systemUTC(), metrics);
            pending = filePending;
            selected = "file".equals(profile.routerQueue()) ?
                    new FileSelectedRouterStore(filePending, routerCapacity, metrics) :
                    new MemorySelectedRouterStore<>(filePending, routerCapacity);
        } else if ("postgresql".equals(profile.pending())) {
            if (source == null) {
                throw new IllegalStateException("pendingConfiguration|error|reason:missingSharedDatasource|datasource:sendium|fallback:none");
            }
            var postgresql = new PostgresqlPendingMessageStore(source, sourceCapacity, Clock.systemUTC(), metrics);
            pending = postgresql;
            selected = "postgresql".equals(profile.routerQueue()) ?
                    new PostgresqlSelectedRouterStore(postgresql, routerCapacity) :
                    new MemorySelectedRouterStore<>(postgresql, routerCapacity);
        } else {
            var memoryPending = new MemoryPendingMessageStore<StandardMessage>(sourceCapacity, StandaloneMessageSnapshot::copy);
            pending = memoryPending;
            selected = new MemorySelectedRouterStore<>(memoryPending, routerCapacity);
            if (metrics != null) {
                memoryPending.bindMetrics(metrics);
            }
        }
        RoutedWorkStore<StandardMessage> routed;
        if ("file".equals(profile.routedWork())) {
            routed = new FileRoutedWorkStore((FilePendingMessageStore) pending, sourceCapacity, recoveryBatchSize, metrics);
        } else if ("postgresql".equals(profile.routedWork())) {
            routed = new PostgresqlRoutedWorkStore((PostgresqlPendingMessageStore) pending, sourceCapacity, recoveryBatchSize);
        } else {
            var memoryRouted = new MemoryRoutedWorkStore<StandardMessage>(sourceCapacity, StandaloneMessageSnapshot::copy);
            if (metrics != null) {
                memoryRouted.bindMetrics(metrics);
            }
            routed = memoryRouted;
        }
        var result = new DefaultOutboundCoordinator<>(pending, selected, routed, recoveryBatchSize, policy);
        if (!result.enforcesDlrPolicy(policy)) {
            throw new IllegalStateException("dlrPolicy|error|reason:unsupportedCoordinator");
        }
        result.start();
        if (metrics != null && selected instanceof MemorySelectedRouterStore<StandardMessage> memorySelected) {
            memorySelected.bindMetrics(metrics);
        }
        return result;
    }

    static OutboundCoordinator<StandardMessage> coordinator(MessageStorageProfile profile, Config config) {
        return coordinator(profile, config, null);
    }

    // The observed parameter registers pipeline startup after worker startup; its payload is not needed.
    void start(@Observes @Priority(Interceptor.Priority.APPLICATION + 100) StartupEvent event) {
        if (coordinator == null) {
            coordinator = coordinators.get();
        }
        var policy = selectedDlrPolicy(config, dlrStorages);
        if (policy != OutboundDlrPolicy.UNRESTRICTED && !coordinator.enforcesDlrPolicy(policy)) {
            throw new IllegalStateException("dlrPolicy|error|reason:selectedPolicyNotEnforced");
        }
        batchSize = positive(config, "selection-batch-size", 100);
        dispatch = new StandardOutboundDispatch(coordinator, new LifecycleRouting(routing));
        processors = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "standalone-outbound");
            thread.setDaemon(true);
            return thread;
        });
        scheduleNextCycle(0);
        logger.info("outboundPipeline|activated");
    }

    private void scheduleNextCycle(long delay) {
        synchronized (schedulingLock) {
            if (!stopping && processorFailure == null) {
                processors.schedule(this::runProcessingCycle, delay, TimeUnit.MILLISECONDS);
            }
        }
    }

    private void runProcessingCycle() {
        synchronized (schedulingLock) {
            if (stopping || processorFailure != null) {
                return;
            }
        }
        try {
            boolean progressed;
            try {
                progressed = process();
            } catch (RuntimeException failure) {
                logFailure("processing cycle", failure);
                progressed = false;
            }
            scheduleNextCycle(progressed ? 0 : 100);
        } catch (RuntimeException | Error failure) {
            synchronized (schedulingLock) {
                processorFailure = failure.getClass().getName();
            }
            logger.error("Standalone outbound processor terminated; readiness is DOWN", failure);
            throw failure;
        }
    }

    @Override
    public HealthCheckResponse call() {
        synchronized (schedulingLock) {
            var health = HealthCheckResponse.named("standalone-outbound")
                    .status(processors != null && !stopping && processorFailure == null);
            if (processorFailure != null) {
                health.withData("failureType", processorFailure);
            }
            return health.build();
        }
    }

    boolean process() {
        boolean progressed = false;
        try {
            retryExecutions();
            if (configuration.getBlnPrpt(AbstractRoutingManager._pause)) {
                return false;
            }
            coordinator.selectToRouter(batchSize);
            for (int i = 0; i < batchSize; i++) {
                var selected = coordinator.takeForRouting(Duration.ZERO);
                if (selected.isEmpty()) {
                    break;
                }
                try {
                    var item = selected.orElseThrow();
                    if (MessageTrace.shouldLog(configuration, MessageTrace.EVENT_ROUTED)) {
                        logger.info("outboundSelection|taken|executionId:{}|sourceIds:{}", item.id().value(),
                                item.sources().stream().map(source -> source.value().toString()).sorted()
                                        .collect(Collectors.joining(",")));
                    }
                    if (dispatch.routeSelected(item).isPresent()) {
                        progressed = true;
                    }
                } catch (Exception failure) {
                    logFailure("routing", failure);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            logFailure("selection", failure);
        }
        try {
            dispatch.retryRoutingTransitions();
        } catch (Exception failure) {
            logFailure("routing transition", failure);
        }
        try {
            for (var worker : workers.getWorkersCopy()) {
                if (!(worker instanceof OutboundProvider<?> provider) || !worker.acceptsMessages() || worker.isPause()) {
                    continue;
                }
                for (int i = 0; i < batchSize; i++) {
                    var work = dispatch.takeForProvider(worker.getFullName(), Duration.ZERO);
                    if (work.isEmpty()) {
                        // A blocked candidate may have relinquished its prefetch slot. End this
                        // destination's bounded cycle; the existing idle delay resumes traversal
                        // without treating deferral as a productive send or spinning immediately.
                        break;
                    }
                    try {
                        var execution = dispatch.submitToProvider(work.orElseThrow(), (OutboundProvider<StandardMessage>) provider);
                        executions.put(work.orElseThrow().id(), execution);
                        progressed = true;
                    } catch (Exception failure) {
                        coordinator.returnToRouted(work.orElseThrow());
                        throw failure;
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            logFailure("provider dispatch", failure);
        }
        return progressed;
    }

    private void retryExecutions() {
        executions.entrySet().removeIf(entry -> {
            var execution = entry.getValue();
            if (execution.isCompletedSuccessfully()) {
                if (MessageTrace.shouldLog(configuration, MessageTrace.EVENT_OUTBOUND_COMPLETED)) {
                    logger.info("outboundExecution|complete|executionId:{}", entry.getKey().value());
                }
                return true;
            }
            execution.retryPendingHandoffs();
            if (execution.hasCompletionFailure()) {
                execution.retryTerminalCleanup();
            }
            return false;
        });
    }

    // The observed parameter registers draining before worker shutdown; its payload is not needed.
    void stop(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE) ShutdownEvent event) throws InterruptedException {
        if (dispatch == null) {
            return;
        }
        dispatch.beginShutdown();
        synchronized (schedulingLock) {
            stopping = true;
            processors.shutdown();
        }
        while (!processors.awaitTermination(1, TimeUnit.SECONDS)) {
            logger.warn("Waiting for standalone outbound processors to stop before ownership restoration");
        }
        boolean drained = false;
        int waits = 0;
        while (!drained) {
            try {
                retryExecutions();
                dispatch.retryRoutingTransitions();
                drained = dispatch.awaitProviderDrain(Duration.ofSeconds(1));
            } catch (RuntimeException failure) {
                logFailure("shutdown drain; retrying required handoffs and cleanup", failure);
                TimeUnit.SECONDS.sleep(1);
            }
            if (!drained && ++waits % 30 == 0) {
                logger.warn("Outbound shutdown still awaiting provider completion; workers and source ownership remain active");
            }
        }
        routing.stop();
        if (!workers.stop()) {
            throw new IllegalStateException("Worker shutdown incomplete; outbound stages remain open");
        }
        dispatch.close();
        coordinator.close();
        logger.info("Standalone outbound pipeline stopped after provider drain");
    }

    private static int positive(Config config, String suffix, int defaultValue) {
        String key = "sendium.message." + suffix;
        int value = config.getOptionalValue(key, Integer.class).orElse(defaultValue);
        if (value <= 0) {
            throw new IllegalArgumentException("messageStorageConfiguration|error|reason:nonPositiveValue|setting:" + key);
        }
        return value;
    }

    static OutboundDlrPolicy selectedDlrPolicy(Config config, Instance<ManagedDlrStorage> storages) {
        String backend = config.getOptionalValue("sendium.dlr.storage.backend", String.class).orElse("postgresql");
        boolean nonDurable = "memory".equals(backend) || "disabled".equals(backend);
        boolean included = config.getOptionalValue("sendium.dlr.persistence.enabled", Boolean.class).orElse(false);
        if (!included) {
            if (nonDurable) {
                throw new IllegalStateException("dlrPolicy|error|reason:selectedModeRequiresIncludedSubsystem");
            }
            return OutboundDlrPolicy.UNRESTRICTED;
        }
        if (storages == null || storages.isUnsatisfied()) {
            if (nonDurable) {
                throw new IllegalStateException("dlrPolicy|error|reason:selectedModeRequiresManagedStorage");
            }
            return OutboundDlrPolicy.UNRESTRICTED;
        }
        return storages.get().outboundDlrPolicy();
    }

    private static Path pendingPath(Config config) {
        String value = config.getConfigValue(MessageStorageProfile.PENDING_PATH).getValue();
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("messageStorageConfiguration|error|reason:missingPendingPath|setting:" + MessageStorageProfile.PENDING_PATH);
        }
        try {
            return Path.of(value);
        } catch (InvalidPathException failure) {
            // Do not include the operator's filesystem path in routine startup diagnostics.
            throw new IllegalArgumentException("messageStorageConfiguration|error|reason:invalidPendingPath|setting:" + MessageStorageProfile.PENDING_PATH);
        }
    }

    private static void logFailure(String operation, Exception failure) {
        if (failure instanceof OutboundStorageException storage) {
            logger.error("Outbound {} failed; ownership retained stage={} reason={} detail={}",
                    operation, storage.stage(), storage.reason(), storage.getMessage());
        } else if (failure instanceof FilterException filter) {
            logger.warn("Outbound {} deferred by filter; ownership retained status={}", operation, filter.getStatusCode());
        } else {
            logger.error("Outbound {} failed; ownership retained failureType={}", operation, failure.getClass().getName());
        }
    }

    /** The activated boundary requires lifecycle-aware providers, not arbitrary legacy worker methods. */
    @Vetoed
    static final class LifecycleRouting extends StandardRoutingManager {
        private final StandardRoutingManager delegate;

        LifecycleRouting(StandardRoutingManager delegate) {
            this.delegate = delegate;
        }

        @Override
        public RoutingLookupResult lookupForLifecycle(StandardMessage message) throws IOException {
            var result = delegate.lookupForLifecycle(message);
            if (result.getDestinations().stream().anyMatch(worker -> !(worker instanceof OutboundProvider<?>))) {
                throw new OutboundStorageException(OutboundStage.Role.ROUTER_QUEUE,
                        OutboundStorageException.Reason.UNSUPPORTED,
                        "outboundRouting|error|reason:unsupportedProviderDestination");
            }
            return result;
        }
    }
}
