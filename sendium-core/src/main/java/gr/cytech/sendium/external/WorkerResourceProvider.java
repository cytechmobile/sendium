package gr.cytech.sendium.external;

import gr.cytech.sendium.auth.CredentialFileWatcher;
import gr.cytech.sendium.core.queue.InMemoryQueueProvider;
import gr.cytech.sendium.core.queue.QueueProvider;
import gr.cytech.sendium.core.smpp.client.SmppClientHolder;
import gr.cytech.sendium.core.worker.DlrService;
import gr.cytech.sendium.core.worker.ForwardMoService;
import gr.cytech.sendium.util.ApplicationLog;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static gr.cytech.sendium.util.ApplicationLog.field;

@ApplicationScoped
@DefaultBean
public class WorkerResourceProvider {
    private static final Logger logger = LoggerFactory.getLogger(WorkerResourceProvider.class);

    public enum Visibility { INTERNAL, EXTERNAL }

    @Inject InMemoryQueueProvider queueProvider;
    @Inject CredentialFileWatcher  credentialFileWatcher;
    @Inject Instance<DlrService> dlrServices;
    @Inject ForwardMoService forwardMoService;
    @Inject SmppClientHolder smppClientHolder;

    public WorkerResourceProvider() {
    }

    public DataSource getDataSource() {
        return null;
    }

    public CredentialFileWatcher getCredentialFileWatcher() {
        return credentialFileWatcher;
    }

    /**
     * Whether Sendium owns the DLR persistence lifecycle in this build. Callers on message paths must check this
     * before {@link #getDlrService()}: an application embedding {@code sendium-core} can leave
     * {@code sendium.dlr.persistence.enabled} unset and take over DLR tracking itself.
     * Startup-selected disabled handling still owns this boundary: ingress must retain DLR request
     * metadata so its admission policy can reject it, rather than silently accepting a downgrade.
     */
    public boolean isDlrPersistenceEnabled() {
        return !dlrServices.isUnsatisfied();
    }

    public DlrService getDlrService() {
        if (dlrServices.isUnsatisfied()) {
            throw new IllegalStateException("Sendium DLR persistence is disabled");
        }
        return dlrServices.get();
    }

    public ForwardMoService getForwardMoService() {
        return forwardMoService;
    }

    public SmppClientHolder getSmppClientHolder() {
        return smppClientHolder;
    }

    public void registerHealthCheckReporter(HealthCheckReporter healthCheckReporter) {
    }

    public void unregisterHealthCheckReporter(HealthCheckReporter healthCheckReporter) {
    }

    public boolean checkIfWorkerExists(String workerFullName) {
        return false;
    }

    public String charMappingOut(String charMapperName, String in) {
        return in;
    }

    public String charMappingIn(String charMapperName, String in) {
        return in;
    }

    public QueueProvider geQueueProvider() {
        return queueProvider;
    }

    public void notifyError(Visibility visibility, String errorMessage, Object... msgArgs) {
        ApplicationLog.write(logger.atError(), "notifyWorkerError", ApplicationLog.Status.ERROR,
                field("visibility", visibility), field("detail", errorMessage));
    }

    public boolean stopExecutor(ExecutorService executor, Logger errorLogger, String name) {
        if (executor == null || executor.isTerminated()) {
            return true;
        }
        executor.shutdown();
        try {
            return executor.awaitTermination(1, TimeUnit.MINUTES);
        } catch (Exception e) {
            Logger targetLogger = errorLogger != null ? errorLogger : logger;
            ApplicationLog.write(targetLogger.atWarn().setCause(e), "awaitExecutorShutdown", ApplicationLog.Status.ERROR,
                    field("executor", name));
        }
        return false;
    }
}
