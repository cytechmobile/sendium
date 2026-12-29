package gr.cytech.sendium.app.outbound;

import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.MessageQueue;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.routing.AbstractRoutingManager;
import gr.cytech.sendium.routing.OutgoingWorkerManager;
import gr.cytech.sendium.routing.StandardOutboundDispatch;
import gr.cytech.sendium.routing.StandardRoutingManager;
import gr.cytech.sendium.util.ApplicationLog;
import io.agroal.api.AgroalDataSource;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.DefaultBean;
import io.quarkus.arc.InjectableInstance;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import jakarta.interceptor.Interceptor;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static gr.cytech.sendium.util.ApplicationLog.field;

/** Standalone-only assembly; importing sendium-core never starts the Accepted dispatcher. */
@ApplicationScoped
@Readiness
public class StandaloneOutboundPipeline implements HealthCheck {
    private static final Logger logger = LoggerFactory.getLogger(StandaloneOutboundPipeline.class);
    @Inject StandardRoutingManager routing;
    @Inject OutgoingWorkerManager workers;
    @Inject Config config;
    @Inject SendiumConfigurationHandler configuration;
    @Inject @Named("accepted") MessageQueue<StandardMessage> acceptedQueue;
    @Inject MeterRegistry metrics;
    private Counter rejectedHandoffs;
    private ScheduledExecutorService processors;
    private int acceptedPollBatchSize;
    private String correlationBackend;
    private final Object schedulingLock = new Object();
    private boolean stopping;
    private String processorFailure;

    @Produces
    @Singleton
    @DefaultBean
    @Named("accepted")
    static Queue<StandardMessage> acceptedQueue(Config config, @DataSource("outbound") InjectableInstance<AgroalDataSource> dataSources) {
        return StandaloneQueueProvider.createAcceptedQueue(config, dataSources);
    }

    void start(@Observes @Priority(Interceptor.Priority.APPLICATION + 100) StartupEvent event) {
        acceptedPollBatchSize = StandaloneQueueProvider.positiveSetting(config, "sendium.message.accepted.poll-batch-size", 500);
        correlationBackend = config.getOptionalValue("sendium.message.provider-correlation.backend", String.class).orElse("memory");
        rejectedHandoffs = metrics.counter("sendium.outbound.worker.handoff.rejected");
        processors = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "standalone-outbound");
            thread.setDaemon(true);
            return thread;
        });
        scheduleNextCycle(0);
        ApplicationLog.write(logger.atInfo(), "activateOutboundPipeline", ApplicationLog.Status.SUCCESS);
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
            scheduleNextCycle(process() ? 0 : 100);
        } catch (RuntimeException | Error failure) {
            synchronized (schedulingLock) {
                processorFailure = failure.getClass().getName();
            }
            ApplicationLog.write(logger.atError().setCause(failure), "outboundDispatch", ApplicationLog.Status.ERROR,
                    field("reason", "processorTerminated"));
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
            if (correlationBackend != null) {
                health.withData("correlationBackend", correlationBackend);
            }
            return health.build();
        }
    }

    boolean process() {
        if (configuration.getBlnPrpt(AbstractRoutingManager._pause)) {
            return false;
        }
        try {
            return StandardOutboundDispatch.dispatchAcceptedBatch(acceptedQueue, routing, rejectedHandoffs, acceptedPollBatchSize) > 0;
        } catch (Exception failure) {
            ApplicationLog.write(logger.atWarn(), "outboundDispatch", ApplicationLog.Status.ERROR,
                    field("reason", failure.getClass().getSimpleName()));
            return false;
        }
    }

    void stop(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE) ShutdownEvent event) throws InterruptedException {
        if (processors == null) {
            return;
        }
        synchronized (schedulingLock) {
            stopping = true;
            processors.shutdown();
        }
        while (!processors.awaitTermination(1, TimeUnit.SECONDS)) {
            ApplicationLog.write(logger.atWarn(), "awaitOutboundPipelineShutdown", ApplicationLog.Status.ERROR,
                    field("reason", "waitTimedOut"));
        }
        routing.stop();
        if (!workers.stop()) {
            throw new IllegalStateException("outboundPipeline|error|reason:workerShutdownIncomplete");
        }
    }
}
