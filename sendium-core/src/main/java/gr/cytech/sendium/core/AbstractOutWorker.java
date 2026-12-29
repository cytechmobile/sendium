package gr.cytech.sendium.core;

import com.google.common.base.Strings;
import com.google.common.util.concurrent.RateLimiter;
import gr.cytech.sendium.conf.PropertyChangeEvent;
import gr.cytech.sendium.conf.PropertyChangeListener;
import gr.cytech.sendium.conf.SendiumConfigurationProvider;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.OutboundQueue;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.worker.DefaultFailDelayPolicy;
import gr.cytech.sendium.core.worker.FailDelayPolicy;
import gr.cytech.sendium.core.worker.FailDelayPolicyAction;
import gr.cytech.sendium.core.worker.OutboundProvider;
import gr.cytech.sendium.core.worker.Tracker;
import gr.cytech.sendium.external.HealthCheckCode;
import gr.cytech.sendium.external.HealthCheckReport;
import gr.cytech.sendium.external.HealthCheckReporter;
import gr.cytech.sendium.external.NoOpVendorKpiHandler;
import gr.cytech.sendium.external.VendorKpiHandler;
import gr.cytech.sendium.external.WorkerResourceProvider;
import gr.cytech.sendium.external.filter.FilterException;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.MessageTrace;
import gr.cytech.sendium.util.SensitiveLogSanitizer;
import gr.cytech.sendium.util.Sleeper;
import gr.cytech.sendium.util.StatsKeeper;
import gr.cytech.sendium.util.TimeUtils;
import io.quarkus.arc.Arc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

import static gr.cytech.sendium.util.ApplicationLog.field;

public abstract class AbstractOutWorker<M extends StandardMessage> implements HealthCheckReporter {
    private static final int MAX_DEQUEUE_BATCH_SIZE = 100;

    public final String[][] prms = {
            {"maxRetries", "1"} // WHY: The retry configuration uses zero as the sentinel for unlimited retries.
            , {"threadCount", "1"}
            , {"debug", "false"}
            , {"pause", "false"}
            , {"suspend", "false"}
            , {"print.msgs", "false"}
            , {"queue.honourPriorities", "false"}
            , {"queue.name", ""}
            , {"tps", "0"}
            , {"filters.beforeDoMessage", ""}
            , {"filters.afterDoMessageSuccess", ""}
            , {"filters.afterDoMessageFailure", ""}
            , {"alert.maxPending", "0"}
            , {"alert.maxRejected", "0"}
            , {"alert.maxQueueSize", "0"}
            , {"fail.action.worker.type", isMessageHandlingSynchronous() ? "SLEEP" : "RE_ENQUEUE_WORKER"}
            , {"fail.action.router.type", "RE_ENQUEUE_ROUTER"}
            // WHY: A synchronous worker needs a delay to avoid busy-looping when it cannot send.
            , {"fail.action.worker.sleep", isMessageHandlingSynchronous() ? "1000" : "0"}
            , {"fail.action.router.sleep", isMessageHandlingSynchronous() ? "2000" : "0"}
            , {"fail.action.delayed.delay", "5000"}
            , {"pause.sleep.ms", "1000"}
            , {"charmapper.enabled", "true"}
            , {"charmapper", ""}
            , {"suspension.policy", SuspensionPolicy.SUSPEND.name()}
            , {"suspension.stopMessages.ms", "-1"}
            , {"suspension.disable.ms", "-1"}
            , {"kpi.enabled", "false"}
            , {"kpi.period.minutes", "60"}
            , {"kpi.volume", "100"}
            , {"kpi.fail.statuses", ""}
            , {"queue.dequeue-batch.size", "1"}
    };
    public final DelayQueue<DelayedMessage<M>> delayQ = new DelayQueue<>();
    public final ConcurrentMap<Integer, Integer> failedMsgCounter = new ConcurrentHashMap<>();
    public int maxRetries;
    public int threadCount;
    public Sleeper sleeper;
    public boolean kpiEnabled = false;
    public volatile boolean keepOnRunning;
    public boolean printMsgs;
    public Logger logger;
    public HealthCheckReport healthCheckReport;

    protected ExecutorService executor;
    protected SendiumConfigurationProvider configurationProvider;
    protected boolean debug;
    protected Tracker<M> messageTracker;

    protected boolean pause;
    protected boolean suspendManually;
    protected boolean suspendAuto;

    protected SuspensionPolicy suspensionPolicy;
    protected long suspensionStart;
    protected boolean suspensionStopAcceptingMessages;
    protected ScheduledExecutorService suspensionMonitorExecutor;

    protected VendorKpiHandler vendorKpiHandler;
    protected WorkerResourceProvider workerResources;

    protected StatsKeeper stats;

    private int prmsIndex = 0;
    public final String[] _maxRetries = prms[prmsIndex++];
    protected final String[] _threadCount = prms[prmsIndex++];
    protected final String[] _debug = prms[prmsIndex++];
    public final String[] _pause = prms[prmsIndex++];
    public final String[] _suspendManually = prms[prmsIndex++];
    protected final String[] _printMsgs = prms[prmsIndex++];
    public final String[] _queuePriority = prms[prmsIndex++];
    public final String[] _queueName = prms[prmsIndex++];
    protected final String[] _tps = prms[prmsIndex++];
    protected final String[] _filtersBeforeDoMsg = prms[prmsIndex++];
    protected final String[] _filtersAfterDoMsgSuccess = prms[prmsIndex++];
    protected final String[] _filtersAfterDoMsgFailure = prms[prmsIndex++];
    public final String[] _alertMaxPending = prms[prmsIndex++];
    public final String[] _alertMaxRejected = prms[prmsIndex++];
    public final String[] _alertMaxQueueSize = prms[prmsIndex++];
    public final String[] _failActionWorkerType = prms[prmsIndex++];
    public final String[] _failActionRouterType = prms[prmsIndex++];
    public final String[] _failActionWorkerSleep = prms[prmsIndex++];
    public final String[] _failActionRouterSleep = prms[prmsIndex++];
    public final String[] _failActionDelayedDelay = prms[prmsIndex++];
    public final String[] _pauseSleepMs = prms[prmsIndex++];
    protected final String[] _charmapperEnabled = prms[prmsIndex++];
    protected final String[] _charmapperName = prms[prmsIndex++];

    public final String[] _suspensionPolicy = prms[prmsIndex++];
    public final String[] _suspensionStopMessagesAfter = prms[prmsIndex++];
    public final String[] _suspensionDisableAfter = prms[prmsIndex++];
    public final String[] _kpiEnabled = prms[prmsIndex++];
    public final String[] _kpiPeriod = prms[prmsIndex++];
    public final String[] _kpiVolume = prms[prmsIndex++];
    public final String[] _kpiFailStatuses = prms[prmsIndex++];
    public final String[] _dequeueBatchSize = prms[prmsIndex++];

    private Queue<M> msgQ;
    /**
     * The queue of the router, used to directly enqueue messages to the router, via {@link #enqueueToRouter}
     */
    private Queue<M> routerQueue;
    private Queue<M> acceptedQueue;
    private String instanceName;
    private long alertMaxPendingQueue;
    private long alertMaxRejectedQueue;
    private long alertMaxQueueSize;
    private PropertyChangeListener propertyChangeListener;
    private volatile int dequeueBatchSize = 1;
    private String fullName;
    private final Thread delayQDrainer = Thread.ofVirtual().unstarted(new Runnable() {
        @Override
        public void run() {
            Thread.currentThread().setName(getFullName() + "_delayQDrainer");
            while (keepOnRunning) {
                DelayedMessage<M> dMsg = null;
                try {
                    dMsg = delayQ.poll(10, TimeUnit.SECONDS);
                    if (dMsg != null && dMsg.getMessage() != null) {
                        enqueue((M) dMsg.getMessage());
                    }
                    dMsg = null;
                } catch (InterruptedException e) {
                    ApplicationLog.write(logger.atDebug(), "requeueDelayedMessage", ApplicationLog.Status.ERROR,
                            field("reason", "interrupted"));
                } catch (Exception ex) {
                    ApplicationLog.write(logger.atWarn().setCause(ex), "requeueDelayedMessage", ApplicationLog.Status.ERROR);
                } finally {
                    if (dMsg != null) {
                        saveMessage((M) dMsg.getMessage());
                    }
                }
            }
        }

        private void saveMessage(final M msg) {
            if (msg == null) {
                ApplicationLog.write(logger.atDebug(), "saveDelayedMessage", ApplicationLog.Status.ERROR,
                        field("reason", "missingMessage"));
            }
            try {
                enqueue(msg);
            } catch (Exception ex) {
                try {
                    msgQ.enqueue(msg);
                } catch (Exception e1) {
                    try {
                        enqueueToRouter(msg);
                    } catch (Exception e2) {
                        workerResources.notifyError(WorkerResourceProvider.Visibility.INTERNAL,
                                "Message ({}) was not possible to be re-enqueued to be persisted, please re-send manually", msg);
                    }
                }
            }
        }
    });
    private List<AbstractOutWorker<M>> beforeDoMsgFilters;
    private List<AbstractOutWorker<M>> afterDoMsgSuccessFilters;
    private List<AbstractOutWorker<M>> afterDoMsgFailureFilters;
    private double transactionsPerSecond;
    private RateLimiter rateLimiter;
    private FailDelayPolicy failDelayPolicy;
    private final ThreadLocal<RetryScheduling<M>> coordinatedRetryScheduling = new ThreadLocal<>();

    protected AbstractOutWorker() {
        this.vendorKpiHandler = new NoOpVendorKpiHandler();
        this.workerResources = new WorkerResourceProvider();
    }

    protected AbstractOutWorker(SendiumConfigurationProvider cp, Queue<M> routerQueue, String type, String instanceName) {
        if (type == null) {
            type = getType();
        }
        configurationProvider = cp;
        keepOnRunning = true;
        this.instanceName = instanceName;
        this.fullName = type + "." + instanceName;
        logger = LoggerFactory.getLogger("smsg.out." + fullName);
        configurationProvider.loadDefaultParams(getParamPrefix(), prms);
        threadCount = 1;
        maxRetries = 1;
        stats = new StatsKeeper();

        this.routerQueue = routerQueue;
        failDelayPolicy = new DefaultFailDelayPolicy(FailDelayPolicyAction.Action.SLEEP, FailDelayPolicyAction.Action.RE_ENQUEUE_ROUTER, 1000, 2000);
        healthCheckReport = new HealthCheckReport(getFullName(), HealthCheckCode.OK);
        this.sleeper = new Sleeper.NoopSleeper();

        this.vendorKpiHandler = new NoOpVendorKpiHandler();
        this.workerResources = new WorkerResourceProvider();
    }

    public AbstractOutWorker(SendiumConfigurationProvider configurationProvider, Queue routerQ) {
        this(configurationProvider, routerQ, null, "test");
    }

    public AbstractOutWorker(SendiumConfigurationProvider cp, String instName, Queue<M> routerQueue) {
        keepOnRunning = true;
        configurationProvider = cp;
        instanceName = instName;
        logger = LoggerFactory.getLogger("smsg.out." + getFullName());
        configurationProvider.loadDefaultParams(getParamPrefix(), prms);
        stats = new StatsKeeper();
        configurationProvider.loadDefaultParams(getParamPrefix(), stats.prms);
        stats.init(configurationProvider);
        this.sleeper = new Sleeper(getFullName());
        this.routerQueue = routerQueue;
        failDelayPolicy = createFailDelayPolicy();
        beforeDoMsgFilters = null;
        afterDoMsgFailureFilters = null;
        afterDoMsgSuccessFilters = null;
        maxRetries = this.configurationProvider.getIntPrpt(_maxRetries);
        threadCount = this.configurationProvider.getIntPrpt(_threadCount);
        debug = this.configurationProvider.getBlnPrpt(_debug);
        configRateLimiter();
        configPrintMsgs();
        configPause();

        this.vendorKpiHandler = new NoOpVendorKpiHandler();
        this.workerResources = new WorkerResourceProvider();
        healthCheckReport = new HealthCheckReport(getFullName(), HealthCheckCode.OK);
        workerResources.registerHealthCheckReporter(this);
    }

    public void setupInstance(SendiumConfigurationProvider cp, String instName, Queue<M> queue) {
        this.keepOnRunning = true;
        this.configurationProvider = cp;
        this.instanceName = instName;
        this.logger = LoggerFactory.getLogger("smsg.out." + getFullName());

        this.configurationProvider.loadDefaultParams(getParamPrefix(), prms);
        this.stats = new StatsKeeper();
        this.configurationProvider.loadDefaultParams(getParamPrefix(), stats.prms);
        this.stats.init(configurationProvider);

        this.sleeper = new Sleeper(getFullName());
        this.routerQueue = queue;
        this.failDelayPolicy = createFailDelayPolicy();

        this.maxRetries = this.configurationProvider.getIntPrpt(_maxRetries);
        this.threadCount = this.configurationProvider.getIntPrpt(_threadCount);
        this.debug = this.configurationProvider.getBlnPrpt(_debug);

        configRateLimiter();
        configPrintMsgs();
        configPause();

        this.healthCheckReport = new HealthCheckReport(getFullName(), HealthCheckCode.OK);
        this.workerResources.registerHealthCheckReporter(this);
    }

    public void init(WorkerResourceProvider resources, Tracker<M> messageTrackerInstance) {
        if (resources != null) {
            this.workerResources = resources;
            msgQ = checkSubscribeMessageQueue();
            configDequeueBatchSize(1, "default");
            registerPropertyChangeListener();
            this.messageTracker = messageTrackerInstance;
            this.messageTracker.init();
        }
    }

    public static void addPhaseToMessage(FilterLifecyclePhase phase, StandardMessage msg) {
        msg.field10 = phase;
    }

    public static void removePhaseFromMessage(StandardMessage msg) {
        msg.field10 = null;
    }

    public static FilterLifecyclePhase getAndRemovePhaseFromMessage(StandardMessage msg) {
        FilterLifecyclePhase phase = (FilterLifecyclePhase) msg.field10;
        removePhaseFromMessage(msg);
        return phase;
    }

    public void setVendorKpiHandler(VendorKpiHandler handler) {
        if (handler != null) {
            this.vendorKpiHandler = handler;
            configKPIs();
        }
    }

    public VendorKpiHandler getVendorKpiHandler() {
        return vendorKpiHandler;
    }

    public StatsKeeper getStats() {
        return stats;
    }

    public final String getInstanceName() {
        return instanceName;
    }

    public final String getFullName() {
        if (fullName == null) {
            fullName = Strings.nullToEmpty(getType()) + "." + Strings.nullToEmpty(getInstanceName());
        }
        return fullName;
    }

    public String getDlrProviderName() {
        return getFullName();
    }

    public long getAlertMaxPendingQueue() {
        return alertMaxPendingQueue;
    }

    public long getAlertMaxRejectedQueue() {
        return alertMaxRejectedQueue;
    }

    public long getAlertMaxQueueSize() {
        return alertMaxQueueSize;
    }

    @Override
    public String toString() {
        return getFullName();
    }

    public abstract M doMessage(int pThreadIndex, M pMsg)
            throws IOException;

    public abstract String getType();

    public boolean isFilter() {
        return false;
    }

    public boolean isMessageTrackerEnabled() {
        return true;
    }

    public Thread start() {
        if (isFilter()) {
            // WHY: The outgoing handler executes filters in its own pipeline; filters do not own a runtime.
            return null;
        }
        keepOnRunning = true;
        int threadsNo = getThreadCount();
        var oldExecutor = executor;
        executor = Executors.newFixedThreadPool(threadsNo, Thread.ofPlatform().name(getFullName() + "-", 1).daemon(false).factory());

        for (int i = 0; i < threadsNo; i++) {
            try {
                executor.execute(new Worker(i));
            } catch (Exception ie) {
                handleException(ie);
            }
        }

        if (oldExecutor != null) {
            oldExecutor.shutdown();
            try {
                oldExecutor.awaitTermination(1, TimeUnit.MINUTES);
            } catch (Exception e) {
                ApplicationLog.write(logger.atWarn().setCause(e), "stopWorkerExecutor", ApplicationLog.Status.ERROR);
            }
        }

        return null;
    }

    public void onBatchUpdate(List<M> msgs) {
    }

    public boolean stop() {
        keepOnRunning = false;
        workerResources.stopExecutor(executor, logger, "internal");
        if (delayQDrainer.isAlive()) {
            try {
                delayQDrainer.interrupt();
                delayQDrainer.join(Duration.ofMinutes(1).toMillis());
            } catch (Exception ie) {
                handleException(ie);
            }
        }
        if (stats.statsCnt > 0 || stats.statsPrd > 0) {
            ApplicationLog.write(logger.atInfo(), "reportWorkerStatistics", ApplicationLog.Status.SUCCESS,
                    field("summary", stats.getResetStats("shutdown")));
        }
        if (suspensionMonitorExecutor != null) {
            suspensionMonitorExecutor.shutdownNow();
            suspensionMonitorExecutor = null;
        }
        workerResources.unregisterHealthCheckReporter(this);
        unregisterPropertyChangeListener();
        Iterator<DelayedMessage<M>> iterator = delayQ.iterator();
        while (iterator.hasNext()) {
            // WHY: Return delayed messages to the router so stopping the worker does not lose scheduled work.
            try {
                msgQ.enqueue((M) iterator.next().getMessage());
            } catch (InterruptedException e) {
                handleException(e);
            }
        }
        messageTracker.stop();
        return true;
    }

    protected void filterBeforeDoMessage(FilterLifecyclePhase phase, M msg) {
        addPhaseToMessage(phase, msg);
    }

    public final void doFilter(FilterLifecyclePhase phase, M msg) throws IOException {
        if (!isFilter()) {
            throw new IllegalStateException("doFilter can only be called in filters.");
        }
        String stat = stats.checkGetStats();
        if (stat != null) {
            ApplicationLog.write(logger.atInfo(), "reportWorkerStatistics", ApplicationLog.Status.SUCCESS, field("summary", stat));
        }
        if (printMsgs) {
            ApplicationLog.write(logger.atInfo(), "printWorkerMessage", ApplicationLog.Status.SUCCESS, field("message", msg));
        }
        filterBeforeDoMessage(phase, msg);
        try {
            doMessage(-1, msg);
        } finally {
            removePhaseFromMessage(msg);
        }
    }

    protected void checkBeforeDoMessageFilters(M msg) throws IOException {
        applyFilters(beforeDoMsgFilters, msg, FilterLifecyclePhase.BEFORE_PROCESSING);
    }

    private void checkAfterDoMessageFailureFilters(M msg) throws IOException {
        applyFilters(afterDoMsgFailureFilters, msg, FilterLifecyclePhase.AFTER_FAILURE);
    }

    private void checkAfterDoMessageSuccessFilters(M msg) throws IOException {
        applyFilters(afterDoMsgSuccessFilters, msg, FilterLifecyclePhase.AFTER_SUCCESS);
    }

    private void applyFilters(List<AbstractOutWorker<M>> filters, M msg, FilterLifecyclePhase phase) throws IOException {
        if (filters != null) {
            // WHY: Capture one filter-list snapshot so a concurrent configuration reload takes effect on the next iteration.
            for (var filter : filters) {
                try {
                    filter.doFilter(phase, msg);
                } catch (FilterException fe) {
                    if (logger.isDebugEnabled()) {
                        ApplicationLog.write(logger.atDebug(), "inspectWorkerFilter", ApplicationLog.Status.SUCCESS,
                                MessageTrace.fields(fe.getMessageObj(), field("filter", filter.getFullName()),
                                        field("statusCode", fe.getStatusCode())));
                    }
                    switch (fe.getStatusCode()) {
                        case MODIFIED:
                        case UNCHANGED:
                            continue;
                            // WHY: The caller can apply failure policies only while it still owns an unconsumed message.
                        case REENQUEUE:
                        case RETRY:
                        case RESCHEDULE:
                        case UNKNOWN:
                        case DROP:
                        default:
                            if (phase == FilterLifecyclePhase.AFTER_SUCCESS) {
                                continue;
                            }
                            throw fe;
                    }
                }
            }
        }
    }

    public void enqueue(M pMsg) throws InterruptedException {
        if (scheduleCoordinatedRetry(pMsg, false, 0)) {
            return;
        }
        if (isFilter()) {
            ApplicationLog.write(logger.atDebug(), "enqueueWorkerMessage", ApplicationLog.Status.ERROR,
                    field("reason", "filterHasNoQueue"));
            return;
        }
        if (!this.keepOnRunning) {
            throw new IllegalStateException("Worker:" + getFullName() + " is stopped, cannot enqueue " + MessageTrace.identifiers(pMsg));
        }
        pMsg.outgateway = getFullName();
        if (MessageTrace.shouldLog(configurationProvider, MessageTrace.EVENT_ENQUEUED)) {
            ApplicationLog.write(logger.atInfo(), "enqueueMessage", ApplicationLog.Status.SUCCESS,
                    MessageTrace.fields(pMsg, field("worker", getFullName())));
        }
        msgQ.enqueue(pMsg);
    }

    public boolean enqueue(M message, long timeoutMillis) {
        Queue<M> queue = msgQ;
        if (!keepOnRunning || isFilter() || queue == null) {
            return false;
        }
        message.outgateway = getFullName();
        return queue.enqueue(message, timeoutMillis);
    }

    public boolean enqueueNoExceptions(M pMsg) {
        try {
            enqueue(pMsg);
            return true;
        } catch (InterruptedException ie) {
            handleException(ie);
            return false;
        }
    }

    public void setAcceptedQueue(Queue<M> queue) {
        acceptedQueue = Objects.requireNonNull(queue);
    }

    protected Queue<M> acceptedQueue() {
        return acceptedQueue;
    }

    private CompletionStage<Void> retryThroughAccepted(M payload, String sourceId) {
        payload.serial = sourceId;
        if (acceptedQueue.enqueue(payload, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.failedFuture(new IllegalStateException(
                ApplicationLog.format("outboundRetry", ApplicationLog.Status.ERROR,
                        ApplicationLog.field("reason", "acceptedQueueRejected"), ApplicationLog.field("sourceId", sourceId))));
    }

    public SendiumConfigurationProvider getConfigurationProvider() {
        return configurationProvider;
    }

    public int getThreadCount() {
        return threadCount;
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    public Tracker<M> getMessageTracker() {
        return messageTracker;
    }

    public int updateSendStatusAndExtID(String hashedProviderMessageId, M message, String providerMessageId) {
        message.extrid = providerMessageId;
        message.field1 = hashedProviderMessageId;
        return messageTracker.updateSendStatusAndExtID(hashedProviderMessageId, message, providerMessageId);
    }

    public String getHashedMessageID(String messageId) {
        return messageTracker.getHashedMessageID(messageId);
    }

    public boolean isDebug() {
        return debug;
    }

    public boolean isPause() {
        return pause || suspendManually || (suspendAuto && suspensionPolicy == SuspensionPolicy.SUSPEND);
    }

    public boolean isManuallySuspended() {
        return suspendManually;
    }

    public boolean isAutoSuspended() {
        return suspendAuto;
    }

    public boolean acceptsMessages() {
        return keepOnRunning && !suspendManually && (!suspendAuto || !suspensionStopAcceptingMessages);
    }

    public void setPause(boolean pPause, boolean pSuspendManually, boolean pSuspendAuto) {
        pause = pPause;
        suspendManually = pSuspendManually;
        suspendAuto = pSuspendAuto;
        if (pause || suspendManually || suspendAuto) {
            final String action = suspendManually ? "MANUALLY SUSPENDED" : pause ? "PAUSED" : "AUTO SUSPENDED";
            ApplicationLog.write(logger.atInfo(), "pauseWorker", ApplicationLog.Status.SUCCESS, field("reason", action));
            // WHY: setupInstance configures pause before init establishes the initial worker queue.
            if (msgQ != null) {
                if (!acceptsMessages()) {
                    dequeueAllToRouter();
                } else {
                    checkSubscribeMessageQueue();
                }
            }
        } else {
            if (msgQ != null) {
                checkSubscribeMessageQueue();
            }
            ApplicationLog.write(logger.atInfo(), "unpausedWorker", ApplicationLog.Status.SUCCESS);
        }
    }

    public boolean isPrintMsgs() {
        return printMsgs;
    }

    public double getTransactionsPerSecond() {
        return transactionsPerSecond;
    }

    public void setTransactionsPerSecond(double tps) {
        transactionsPerSecond = tps;
    }

    protected void configRateLimiter() {
        double oldTps = getTransactionsPerSecond();
        double tps = Double.parseDouble(configurationProvider.getPrpt(_tps));

        try {
            if (tps > 0) {
                setTransactionsPerSecond(tps);
            } else if (tps == 0) {
                setTransactionsPerSecond(Double.MAX_VALUE);
            }
            ApplicationLog.write(logger.atDebug(), "configureWorkerRate", ApplicationLog.Status.SUCCESS,
                    field("oldTps", oldTps), field("tps", getTransactionsPerSecond()));
            rateLimiter = RateLimiter.create(getTransactionsPerSecond());
        } catch (Exception ex) {
            handleException(ex);
            rateLimiter = RateLimiter.create(oldTps);
        }
    }

    protected void applyRateLimit() {
        if (rateLimiter != null) {
            rateLimiter.acquire();
        }
    }

    protected void setRateToRateLimiter(double rate) {
        if (rateLimiter != null) {
            rateLimiter.setRate(rate);
        }
    }

    public void dequeueAllToRouter() {
        if (isFilter()) {
            ApplicationLog.write(logger.atDebug(), "drainWorkerQueue", ApplicationLog.Status.ERROR,
                    field("reason", "filterHasNoQueue"));
            return;
        }
        workerResources.geQueueProvider().unsubscribe(getFullName(), getQueueName());
    }

    public Queue<M> checkSubscribeMessageQueue() {
        if (isFilter()) {
            msgQ = null;
            return null;
        }
        var oldq = msgQ;
        msgQ = workerResources.geQueueProvider().subscribe(getFullName(), getQueueName(), configurationProvider.getBlnPrpt(_queuePriority));
        if (oldq != null && !oldq.isEmpty()) {
            oldq.drainTo(msgQ);
        }
        return getMsgQueue();
    }

    public String getQueueName() {
        String queueName = configurationProvider.getPrpt(_queueName);
        return Strings.isNullOrEmpty(queueName) ? instanceName : queueName;
    }

    /**
     * Enqueue messages directly to the queue of the router.
     *
     * @param msg The message to enqueue to the router
     */
    public final void enqueueToRouter(M msg) throws InterruptedException {
        if (scheduleCoordinatedRetry(msg, true, 0)) {
            return;
        }
        routerQueue.enqueue(msg);
        if (MessageTrace.shouldLog(configurationProvider, MessageTrace.EVENT_ENQUEUED)) {
            ApplicationLog.write(logger.atInfo(), "enqueueMessage", ApplicationLog.Status.SUCCESS,
                    MessageTrace.fields(msg, field("destination", "router")));
        }
    }

    public void enqueueToRouterNoExceptions(M msg) {
        while (true) {
            try {
                enqueueToRouter(msg);
                return;
            } catch (Exception e) {
                ApplicationLog.write(logger.atWarn().setCause(e), "reenqueueWorkerMessage", MessageTrace.Status.RETRY,
                        MessageTrace.fields(msg, field("destination", "router")));
                TimeUtils.sleep(100, TimeUnit.MILLISECONDS);
            }
        }
    }

    public final void enqueueDelayed(M msg, long delay) {
        if (scheduleCoordinatedRetry(msg, false, delay)) {
            return;
        }
        if (isFilter()) {
            throw new UnsupportedOperationException("Filters do not have queues");
        }
        delayQ.add(new DelayedMessage<>(msg, delay));
        if (!delayQDrainer.isAlive()) {
            delayQDrainer.start();
        }
    }

    public Queue<M> getRouterQueue() {
        return routerQueue;
    }

    public void setRouterQueue(Queue q) {
        this.routerQueue = q;
    }

    public void setKeepOnRunning(boolean keepOnRunning) {
        this.keepOnRunning = keepOnRunning;
    }

    public boolean isKeepOnRunning() {
        return keepOnRunning;
    }

    public Queue<M> getMsgQueue() {
        if (isFilter()) {
            throw new UnsupportedOperationException("Filters do not have queues");
        }
        return msgQ;
    }

    public int getVendorFailRate() {
        if (vendorKpiHandler.isEnabled()) {
            return vendorKpiHandler.getFailureRate(workerResources);
        }
        return -1;
    }

    public int getVendorDeliveredRate() {
        if (vendorKpiHandler.isEnabled()) {
            return vendorKpiHandler.getDeliveredRate(workerResources);
        }
        return -1;
    }

    public int getVendorPendingRate() {
        if (vendorKpiHandler.isEnabled()) {
            return vendorKpiHandler.getPendingRate(workerResources);
        }
        return -1;
    }

    public String getVendorKPIsAcceptedFinalState(String dlr) {
        return vendorKpiHandler.getAcceptedFinalState(dlr);
    }

    public DelayQueue<DelayedMessage<M>> getDelayQueue() {
        return delayQ;
    }

    public List<AbstractOutWorker<M>> getBeforeDoMsgFilters() {
        if (beforeDoMsgFilters == null) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(beforeDoMsgFilters);
    }

    public void setBeforeDoMsgFilters(List<AbstractOutWorker<M>> beforeDoMsgFilters) {
        if (beforeDoMsgFilters != null) {
            ApplicationLog.write(logger.atInfo(), "configureWorkerFilters", ApplicationLog.Status.SUCCESS,
                    field("stage", "beforeDoMessage"), field("filters", beforeDoMsgFilters));
        }
        this.beforeDoMsgFilters = beforeDoMsgFilters;
    }

    public List<AbstractOutWorker<M>> getAfterDoMsgSuccessFilters() {
        if (afterDoMsgSuccessFilters == null) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(afterDoMsgSuccessFilters);
    }

    public void setAfterDoMsgSuccessFilters(List<AbstractOutWorker<M>> afterDoMsgSuccessFilters) {
        if (afterDoMsgSuccessFilters != null) {
            ApplicationLog.write(logger.atInfo(), "configureWorkerFilters", ApplicationLog.Status.SUCCESS,
                    field("stage", "afterDoMessageSuccess"), field("filters", afterDoMsgSuccessFilters));
        }
        this.afterDoMsgSuccessFilters = afterDoMsgSuccessFilters;
    }

    public List<AbstractOutWorker<M>> getAfterDoMsgFailureFilters() {
        if (afterDoMsgFailureFilters == null) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(afterDoMsgFailureFilters);
    }

    public void setAfterDoMsgFailureFilters(List<AbstractOutWorker<M>> afterDoMsgFailureFilters) {
        if (afterDoMsgFailureFilters != null) {
            ApplicationLog.write(logger.atInfo(), "configureWorkerFilters", ApplicationLog.Status.SUCCESS,
                    field("stage", "afterDoMessageFailure"), field("filters", afterDoMsgFailureFilters));
        }
        this.afterDoMsgFailureFilters = afterDoMsgFailureFilters;
    }

    public String getBeforeDoMsgFiltersList() {
        return configurationProvider.getPrpt(_filtersBeforeDoMsg);
    }

    public String getAfterDoMsgSuccessFiltersList() {
        return configurationProvider.getPrpt(_filtersAfterDoMsgSuccess);
    }

    public String getAfterDoMsgFailureFiltersList() {
        return configurationProvider.getPrpt(_filtersAfterDoMsgFailure);
    }

    /**
     * Check whether charmapping should be performed for the given message
     * and return the message's original body, which will be used to reset it if submit fails
     *
     * @param msg the message to check if charmap should be performed. If it should, then the result of charMap should
     *            be saved in message's body and original body should be returned
     * @return the message's original body, before any charmapping occurs
     */
    protected String doCharMap(M msg) {
        if (isFilter() || (msg.type != StandardMessage.MSG_TEXT && msg.type != StandardMessage.MSG_FLASH)) {
            return msg.body;
        }

        String original = msg.body;
        msg.body = charMap(msg.body);
        return original;
    }

    protected String charMap(String in) {
        String charmapName = null;
        if (configurationProvider.getBlnPrpt(_charmapperEnabled)) {
            charmapName = configurationProvider.getPrpt(_charmapperName);
        }
        return workerResources.charMappingOut(charmapName, in);
    }

    public String getParamPrefix() {
        return "outSms.instance." + getInstanceName();
    }

    public void prependInstanceName(String[][] params) {
        for (int i = 0; i < params.length; i++) {
            params[i][0] = getParamPrefix() + "." + params[i][0];
        }
    }

    /**
     * Called when a property was modified. Implementations should check if the key applies to one of it's
     * properties, make the change and return true, otherwise they must pass the call to their parent.
     * <br />
     * <b>If property change is not consumed, it must call the parent implementation</b>
     *
     * @param key      The name of the property changing
     * @param newValue The new value of the property
     * @param oldValue The old value of the property
     * @return true if property was consumed by the implementation, false otherwise
     */
    protected boolean myPropertyChange(String key, String newValue, String oldValue) {
        return false;
    }

    private void myPropertyChange(PropertyChangeEvent evt) {
        String key = evt.getKey();
        String newValue = evt.getNewValue();
        String oldValue = evt.getOldValue();
        if (logger.isTraceEnabled()) {
            ApplicationLog.write(logger.atTrace(), "configureWorkerProperty", ApplicationLog.Status.SUCCESS,
                    field("key", key), field("newValue", SensitiveLogSanitizer.maskValue(key, newValue)),
                    field("oldValue", SensitiveLogSanitizer.maskValue(key, oldValue)));
        }
        // WHY: Update the shared worker properties here so core behavior does not depend on subclass propagation.
        if (localMyPropertyChange(key, newValue, oldValue) ||
                myPropertyChange(key, newValue, oldValue)) {
            return;
        }
        stats.doPropertyChange(configurationProvider, evt);
    }

    private boolean localMyPropertyChange(String key, String newValue, String oldValue) {
        messageTracker.configure(key, newValue, oldValue);
        if (key.equals(_debug[0])) {
            debug = configurationProvider.getBlnPrpt(_debug);
        } else if (key.equals(_printMsgs[0])) {
            configPrintMsgs();
        } else if (key.equals(_pause[0]) || key.equals(_suspendManually[0]) || key.equals(_suspensionPolicy[0])) {
            configPause();
        } else if (key.equals(_suspensionDisableAfter[0]) || key.equals(_suspensionStopMessagesAfter[0])) {
            setupAutoSuspensionMonitor();
        } else if (key.equals(_maxRetries[0])) {
            maxRetries = configurationProvider.getIntPrpt(_maxRetries);
        } else if (key.equals(_tps[0])) {
            configRateLimiter();
        } else if (key.equals(_failActionWorkerSleep[0])) {
            failDelayPolicy = createFailDelayPolicy();
        } else if (key.equals(_failActionRouterSleep[0])) {
            failDelayPolicy = createFailDelayPolicy();
        } else if (key.equals(_failActionWorkerType[0])) {
            failDelayPolicy = createFailDelayPolicy();
        }  else if (key.equals(_kpiEnabled[0]) || key.equals(_kpiPeriod[0]) || key.equals(_kpiVolume[0]) || key.equals(_kpiFailStatuses[0])) {
            configKPIs();
        } else if (key.equals(_failActionRouterType[0])) {
            failDelayPolicy = createFailDelayPolicy();
        } else if (key.equals(_alertMaxPending[0]) || key.equals(_alertMaxRejected[0]) || key.equals(_alertMaxQueueSize[0])) {
            configAlertQueue();
        } else if (key.equals(_dequeueBatchSize[0])) {
            configDequeueBatchSize(dequeueBatchSize, "current");
        } else {
            return false;
        }
        return true;
    }

    private void configDequeueBatchSize(int fallback, String fallbackKind) {
        String configured = configurationProvider.getPrpt(_dequeueBatchSize);
        try {
            int size = Integer.parseInt(configured == null ? "" : configured.trim());
            if (size >= 1 && size <= MAX_DEQUEUE_BATCH_SIZE) {
                dequeueBatchSize = size;
                return;
            }
        } catch (NumberFormatException ignored) {
            // WHY: Non-numeric values follow the same fallback as out-of-range values.
        }
        dequeueBatchSize = fallback;
        ApplicationLog.write(logger.atWarn(), "workerConfiguration", ApplicationLog.Status.ERROR,
                ApplicationLog.field("worker", getFullName()), ApplicationLog.field("setting", _dequeueBatchSize[0]),
                ApplicationLog.field("reason", "invalidDequeueBatchSize"), ApplicationLog.field("allowedMax", MAX_DEQUEUE_BATCH_SIZE),
                ApplicationLog.field("fallback", fallbackKind), ApplicationLog.field("dequeueBatchSize", fallback));
    }

    private void configPrintMsgs() {
        printMsgs = configurationProvider.getBlnPrpt(_printMsgs);
    }

    protected void configAlertQueue() {
        alertMaxPendingQueue = configurationProvider.getLongPrpt(_alertMaxPending);
        alertMaxRejectedQueue = configurationProvider.getLongPrpt(_alertMaxRejected);
        alertMaxQueueSize = configurationProvider.getLongPrpt(_alertMaxQueueSize);
        ApplicationLog.write(logger.atInfo(), "configureWorkerAlerts", ApplicationLog.Status.SUCCESS,
                field("maxPending", alertMaxPendingQueue), field("maxRejected", alertMaxRejectedQueue),
                field("maxQueueSize", alertMaxQueueSize));
    }

    public void configKPIs() {
        if (vendorKpiHandler != null) {
            vendorKpiHandler.configure(configurationProvider, this);
            this.kpiEnabled = vendorKpiHandler.isEnabled();
        }
    }

    public void configPause() {
        boolean oldPause = pause;
        boolean newPause = configurationProvider.getBlnPrpt(_pause);
        boolean oldSuspend = suspendManually;
        boolean newSuspend = configurationProvider.getBlnPrpt(_suspendManually);

        var oldPolicy = suspensionPolicy;
        suspensionPolicy = SuspensionPolicy.of(configurationProvider.getPrpt(_suspensionPolicy));

        if (oldPolicy != null && oldPolicy != suspensionPolicy) {
            ApplicationLog.write(logger.atWarn(), "configureSuspensionPolicy", ApplicationLog.Status.SUCCESS,
                    field("policy", suspensionPolicy));
        }

        if (oldPause != newPause || oldSuspend != newSuspend || (oldPolicy != null && oldPolicy != suspensionPolicy)) {
            setPause(newPause, newSuspend, suspendAuto);
        }
    }

    public void initiateAutoSuspension() {
        suspendAuto = true;
        suspensionStart = System.currentTimeMillis();
        setupAutoSuspensionMonitor();
    }

    protected void setupAutoSuspensionMonitor() {
        if (suspensionMonitorExecutor != null) {
            suspensionMonitorExecutor.shutdownNow();
            suspensionMonitorExecutor = null;
        }
        if (!suspendAuto) {
            return;
        }
        int suspensionDisableMs = configurationProvider.getIntPrpt(_suspensionDisableAfter);
        int suspensionStopMessagesMs = configurationProvider.getIntPrpt(_suspensionStopMessagesAfter);
        if (suspensionDisableMs == 0) {
            suspensionActionDisable();
            return;
        } else if (suspensionStopMessagesMs == 0) {
            suspensionActionStopMessages();
        }
        if (suspensionDisableMs > 0 || suspensionStopMessagesMs > 0) {
            suspensionMonitorExecutor = Executors.newScheduledThreadPool(1, Thread.ofVirtual().name("suspensionMonitorExecutor-", 1).factory());
            if (suspensionDisableMs > 0) {
                suspensionMonitorExecutor.schedule(this::suspensionActionDisable, suspensionDisableMs, TimeUnit.MILLISECONDS);
            }
            if (suspensionStopMessagesMs > 0) {
                suspensionMonitorExecutor.schedule(this::suspensionActionStopMessages, suspensionStopMessagesMs, TimeUnit.MILLISECONDS);
            }
        }
        setPause(pause, suspendManually, suspendAuto);
    }

    protected void endAutoSuspension() {
        suspendAuto = false;
        suspensionStart = 0;
        if (suspensionMonitorExecutor != null) {
            suspensionMonitorExecutor.shutdownNow();
            suspensionMonitorExecutor = null;
        }
        setPause(pause, suspendManually, suspendAuto);
    }

    protected void suspensionActionDisable() {
        if (!suspendAuto) {
            ApplicationLog.write(logger.atWarn(), "disableSuspendedWorker", ApplicationLog.Status.ERROR,
                    field("reason", "notAutoSuspended"));
            return;
        }
        int period = configurationProvider.getIntPrpt(_suspensionDisableAfter);
        workerResources.notifyError(WorkerResourceProvider.Visibility.EXTERNAL, "Worker:{} DISABLED after suspension period: {}ms", getFullName(), period);
        if (!workerResources.checkIfWorkerExists(getFullName())) {
            ApplicationLog.write(logger.atWarn(), "disableSuspendedWorker", ApplicationLog.Status.SUCCESS,
                    field("reason", "disabledDuringStart"), field("action", "stop"));
            try {
                this.stop();
            } catch (Exception e) {
                ApplicationLog.write(logger.atWarn().setCause(e), "disableSuspendedWorker", ApplicationLog.Status.ERROR,
                        field("action", "stop"));
            }
            this.keepOnRunning = false;
        }
        configurationProvider.storeProperties(Map.of(getParamPrefix() + ".enable", "false"));
    }

    protected void suspensionActionStopMessages() {
        if (!suspendAuto) {
            ApplicationLog.write(logger.atWarn(), "stopSuspendedWorkerIntake", ApplicationLog.Status.ERROR,
                    field("reason", "notAutoSuspended"));
            return;
        }
        int period = configurationProvider.getIntPrpt(_suspensionStopMessagesAfter);
        workerResources.notifyError(WorkerResourceProvider.Visibility.EXTERNAL,
                "Worker: {} STOPPING receiving messages from router (and rerouting any messages in current queue) after suspension period: {}ms",
                getFullName(), period);
        suspensionStopAcceptingMessages = true;
        dequeueAllToRouter();
        if (suspensionMonitorExecutor != null && suspensionMonitorExecutor instanceof ScheduledThreadPoolExecutor tpe && tpe.getQueue().isEmpty()) {
            suspensionMonitorExecutor.shutdownNow();
            suspensionMonitorExecutor = null;
        }
    }

    private void registerPropertyChangeListener() {
        propertyChangeListener = this::myPropertyChange;
        configurationProvider.addPropertyChangeListener(propertyChangeListener);
    }

    private void unregisterPropertyChangeListener() {
        configurationProvider.removePropertyChangeListener(propertyChangeListener);
    }

    /**
     * This method decides whether the current worker implementation handles messages synchronously
     * in doMessage, or if the response is asynchronous, thus a null response does not necessarily mean
     * that the message handling was successful
     *
     * @return whether the message handling is synchronous
     */
    public boolean isMessageHandlingSynchronous() {
        return true;
    }

    public void onMessageTemporaryFailed(M m) {
        onMessageFailed(m, true);
    }

    public void onMessageFailed(M m) {
        onMessageFailed(m, false);
    }

    protected void onMessageFailed(M m, boolean shouldAttemptWorkerRetry) {
        int internalTries = failedMsgCounter.getOrDefault(m.msgId, 0);
        internalTries++;
        boolean enqueueInstead = false;
        M msg = m;
        try {
            checkAfterDoMessageFailureFilters(m);
        } catch (FilterException fe) {
            switch (fe.getStatusCode()) {
                case DROP:
                    m = null;
                    break;
                case RETRY:
                    m = (M) fe.getMessageObj();
                    internalTries = getMaxRetries() + 1;
                    break;
                case RESCHEDULE:
                    ApplicationLog.write(logger.atWarn(), "applyWorkerFilterStatus", ApplicationLog.Status.ERROR,
                            field("reason", "rescheduleUnsupported"), field("action", "requeue"));
                    // fall through
                case UNKNOWN:
                case REENQUEUE:
                default:
                    m = (M) fe.getMessageObj();
                    internalTries = getMaxRetries() + 1;
                    enqueueInstead = true;
                    break;
            }
        } catch (Exception e) {
            ApplicationLog.write(logger.atError().setCause(e), "processWorkerMessage", ApplicationLog.Status.ERROR);
        }

        if (!shouldAttemptWorkerRetry || m != msg || (internalTries >= getMaxRetries() && getMaxRetries() != 0)) {
            if (m != null) {
                if (MessageTrace.shouldLog(configurationProvider, MessageTrace.EVENT_DELIVERY_FAILED)) {
                    ApplicationLog.write(logger.atInfo(), "deliverMessage", ApplicationLog.Status.ERROR,
                            MessageTrace.fields(msg, field("mode", "async"), field("tries", internalTries)));
                }
                handleMessageFailInWorker("async", m, enqueueInstead);
            }
            return;
        }

        failedMsgCounter.put(m.msgId, internalTries);

        if (MessageTrace.shouldLog(configurationProvider, MessageTrace.EVENT_DELIVERY_RETRY)) {
            ApplicationLog.write(logger.atInfo(), "deliverMessage", MessageTrace.Status.RETRY,
                    MessageTrace.fields(msg, field("mode", "async"), field("tries", internalTries)));
        }

        m = doFailDelayWorkerRetryPolicyAction(m, internalTries);

        if (m != null) {
            enqueueNoExceptions(m);
        }
    }

    /** Applies the production failure policy while replacing its runtime queue scheduling boundary. */
    protected CompletionStage<Void> coordinateFailure(M message, boolean workerRetry,
                                                       BiFunction<M, Boolean, CompletionStage<Void>> retry) {
        return captureRetryScheduling(() -> onMessageFailed(message, workerRetry), retry);
    }

    /** Preserves the worker loop's before-processing filter rejection policy. */
    protected CompletionStage<Void> coordinatePreparationFailure(M message, boolean enqueueInstead,
                                                                  BiFunction<M, Boolean, CompletionStage<Void>> retry) {
        return captureRetryScheduling(() -> handleMessageFailInWorker("coordinated", message, enqueueInstead), retry);
    }

    private CompletionStage<Void> captureRetryScheduling(Runnable failurePolicy,
                                                          BiFunction<M, Boolean, CompletionStage<Void>> retry) {
        if (coordinatedRetryScheduling.get() != null) {
            throw new IllegalStateException("Nested failure policy capture is not supported");
        }
        var scheduling = new RetryScheduling<M>(retry);
        coordinatedRetryScheduling.set(scheduling);
        try {
            failurePolicy.run();
        } finally {
            coordinatedRetryScheduling.remove();
        }
        scheduling.dispatches.forEach(Runnable::run);
        return CompletableFuture.allOf(scheduling.operations.toArray(CompletableFuture[]::new));
    }

    private boolean scheduleCoordinatedRetry(M message, boolean router, long delay) {
        RetryScheduling<M> scheduling = coordinatedRetryScheduling.get();
        if (scheduling == null) {
            return false;
        }
        var result = new CompletableFuture<Void>();
        scheduling.operations.add(result);
        Runnable submit = () -> {
            try {
                scheduling.retry.apply(message, router).whenComplete((ignored, failure) -> {
                    if (failure == null) {
                        result.complete(null);
                    } else {
                        result.completeExceptionally(failure);
                    }
                });
            } catch (RuntimeException failure) {
                result.completeExceptionally(failure);
            }
        };
        if (delay > 0) {
            scheduling.dispatches.add(() -> CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS).execute(submit));
        } else {
            scheduling.dispatches.add(submit);
        }
        return true;
    }

    public void onMessageSuccess(M msg) throws IOException {
        try {
            failedMsgCounter.remove(msg.msgId);
            checkAfterDoMessageSuccessFilters(msg);
        } catch (FilterException fe) {
            ApplicationLog.write(logger.atWarn().setCause(fe), "applyWorkerSuccessFilter", ApplicationLog.Status.ERROR,
                    MessageTrace.fields(msg));
        }
    }

    protected void handleMessageFailInWorker(String id, M m, boolean enqueueInstead) {
        if (m != null) {
            try {
                ApplicationLog.write(logger.atInfo(), "beginWorkerRequeue", ApplicationLog.Status.SUCCESS,
                        MessageTrace.fields(m, field("workerThread", id)));
                if (enqueueInstead) {
                    if (routerQueue == null) {
                        ApplicationLog.write(logger.atWarn(), "reenqueueWorkerMessage", ApplicationLog.Status.ERROR,
                                field("worker", getFullName()), field("reason", "missingRouterQueue"));
                        enqueueFallback(m);
                    } else {
                        enqueueToRouter(m);
                    }
                } else {
                    if (++m.rtxCnt < 1) {
                        m.rtxCnt = 1;
                    }
                    doFailDelayWorkerEndRetryPolicyAction(m);
                }
            } catch (InterruptedException ie) {
                RetryScheduling<M> scheduling = coordinatedRetryScheduling.get();
                if (scheduling != null) {
                    scheduling.operations.add(CompletableFuture.failedFuture(ie));
                    Thread.currentThread().interrupt();
                }
                handleException(ie);
            }
            failedMsgCounter.remove(m.msgId);
        }
    }

    private void enqueueFallback(M message) throws InterruptedException {
        if (!scheduleCoordinatedRetry(message, false, 0)) {
            msgQ.enqueue(message);
        }
    }

    protected M doFailDelayWorkerRetryPolicyAction(M m, int tries) {
        FailDelayPolicyAction action = failDelayPolicy.getActionForMessage(m, FailDelayPolicy.Stage.WORKER_RETRY, tries);
        if (action.sleepBeforeActionMs > 0) {
            sleeper.sleep(action.sleepBeforeActionMs, TimeUnit.MILLISECONDS);
        }
        switch (action.action) {
            case RE_ENQUEUE_WORKER:
                try {
                    enqueue(m);
                    m = null;
                } catch (InterruptedException e) {
                    handleException(e);
                }
                break;
            case RE_ENQUEUE_ROUTER:
                try {
                    if (++m.rtxCnt < 1) {
                        m.rtxCnt = 1;
                    }
                    enqueueToRouter(m);
                    failedMsgCounter.remove(m.msgId);
                    m = null;
                } catch (InterruptedException e) {
                    handleException(e);
                }
                break;
            case RE_ENQUEUE_WORKER_DELAYED:
                enqueueDelayed(m, configurationProvider.getLongPrpt(_failActionDelayedDelay));
                m = null;
                break;
            case CUSTOM:
                if (!customFailAction(m, FailDelayPolicy.Stage.WORKER_RETRY, tries)) {
                    failedMsgCounter.remove(m.msgId);
                    m = null;
                }
                break;
            case SLEEP:
            default:
        }
        if (action.sleepAfterActionMs > 0) {
            sleeper.sleep(action.sleepAfterActionMs, TimeUnit.MILLISECONDS);
        }

        return m;
    }

    protected void doFailDelayWorkerEndRetryPolicyAction(M m) throws InterruptedException {
        FailDelayPolicyAction action = failDelayPolicy.getActionForMessage(m, FailDelayPolicy.Stage.WORKER_END_RETRY, m.rtxCnt);
        if (action.sleepBeforeActionMs > 0) {
            sleeper.sleep(action.sleepBeforeActionMs, TimeUnit.MILLISECONDS);
        }
        switch (action.action) {
            case CUSTOM:
                if (customFailAction(m, FailDelayPolicy.Stage.WORKER_END_RETRY, m.rtxCnt)) {
                    if (routerQueue == null) {
                        ApplicationLog.write(logger.atWarn(), "reenqueueWorkerMessage", ApplicationLog.Status.ERROR,
                                field("worker", getFullName()), field("reason", "missingRouterQueue"));
                        enqueueFallback(m);
                    } else {
                        enqueueToRouter(m);
                    }
                }
                break;
            case RE_ENQUEUE_WORKER_DELAYED:
            case RE_ENQUEUE_WORKER:
            case SLEEP:
            default:
                // WHY: Avoid re-enqueueing to the same worker when its configuration says to return the message to the router.
                ApplicationLog.write(logger.atInfo(), "overrideWorkerFailureAction", ApplicationLog.Status.SUCCESS,
                        field("previousAction", action.action), field("action", FailDelayPolicyAction.Action.RE_ENQUEUE_ROUTER));
                //fall through
            case RE_ENQUEUE_ROUTER:
                if (routerQueue == null) {
                    ApplicationLog.write(logger.atWarn(), "reenqueueWorkerMessage", ApplicationLog.Status.ERROR,
                            field("worker", getFullName()), field("reason", "missingRouterQueue"));
                    enqueueFallback(m);
                } else {
                    enqueueToRouter(m);
                }
                break;
        }
        if (action.sleepAfterActionMs > 0) {
            sleeper.sleep(action.sleepAfterActionMs, TimeUnit.MILLISECONDS);
        }
    }

    public HealthCheckReport getHealthCheckReport() {
        return healthCheckReport;
    }

    public HealthCheckReport checkAndGetHealthCheckReport() {
        healthCheckReport = new HealthCheckReport(healthCheckReport.getId(), healthCheckReport.getStatus());
        return healthCheckReport;
    }

    public void handleException(Throwable t) {
        if (t != null) {
            ApplicationLog.write(logger.atWarn().setCause(t), "handleWorkerException", ApplicationLog.Status.ERROR,
                    field("failureType", t.getClass().getName()));
        } else {
            ApplicationLog.write(logger.atWarn(), "handleWorkerException", ApplicationLog.Status.ERROR,
                    field("reason", "missingThrowable"));
        }
    }

    public DataSource getDataSource() {
        return workerResources.getDataSource();
    }

    public WorkerResourceProvider getWorkerResources() {
        return workerResources;
    }

    protected FailDelayPolicy createFailDelayPolicy() {
        long sleepBeforeWorker = configurationProvider.getLongPrpt(_failActionWorkerSleep[0],
                Long.parseLong(_failActionWorkerSleep[1]));
        long sleepBeforeRouter = configurationProvider.getLongPrpt(_failActionRouterSleep[0],
                Long.parseLong(_failActionRouterSleep[1]));

        FailDelayPolicyAction.Action workerAction = FailDelayPolicyAction.Action.SLEEP;
        FailDelayPolicyAction.Action routerAction = FailDelayPolicyAction.Action.RE_ENQUEUE_ROUTER;

        String workerActStr = configurationProvider.getPrpt(_failActionWorkerType);
        String routerActStr = configurationProvider.getPrpt(_failActionRouterType);
        for (FailDelayPolicyAction.Action action : FailDelayPolicyAction.Action.values()) {
            if (action.toString().equalsIgnoreCase(workerActStr)) {
                workerAction = action;
            }
            if (action.toString().equalsIgnoreCase(routerActStr)) {
                routerAction = action;
            }
        }
        return new DefaultFailDelayPolicy(workerAction, routerAction, sleepBeforeWorker, sleepBeforeRouter);
    }

    public final FailDelayPolicy getFailDelayPolicy() {
        return failDelayPolicy;
    }

    public final void setFailDelayPolicy(FailDelayPolicy policy) {
        if (policy == null) {
            ApplicationLog.write(logger.atWarn(), "configureFailDelayPolicy", ApplicationLog.Status.ERROR,
                    field("reason", "missingPolicy"));
            return;
        }
        this.failDelayPolicy = policy;
    }

    /**
     * The custom action of the worker during a message failure.
     * <br />
     * <b>WARNING</b> Using the custom action you must make sure that the message does not end in an infinite loop!
     *
     * @return true to continue with normal operations of the message, false to drop the message
     */
    protected boolean customFailAction(M msg, FailDelayPolicy.Stage stage, int trial) {
        ApplicationLog.write(logger.atWarn(), "applyCustomFailureAction", ApplicationLog.Status.SUCCESS,
                field("worker", getFullName()), field("action", "noOp"));
        return true;
    }

    private static final class RetryScheduling<M extends StandardMessage> {
        private final BiFunction<M, Boolean, CompletionStage<Void>> retry;
        private final java.util.ArrayList<CompletableFuture<Void>> operations = new java.util.ArrayList<>();
        private final java.util.ArrayList<Runnable> dispatches = new java.util.ArrayList<>();

        private RetryScheduling(BiFunction<M, Boolean, CompletionStage<Void>> retry) {
            this.retry = retry;
        }
    }

    public enum FilterLifecyclePhase {
        DURING_ROUTING, BEFORE_PROCESSING, AFTER_SUCCESS, AFTER_FAILURE, BEFORE_INSERT;
    }

    public enum SuspensionPolicy {
        SUSPEND, RETRY_ROUTER, FAIL;

        public static SuspensionPolicy of(String prop) {
            return Arrays.stream(SuspensionPolicy.values()).filter(sp -> sp.name().equalsIgnoreCase(prop)).findFirst()
                    .orElse(SuspensionPolicy.SUSPEND);
        }
    }

    public static class DelayedMessage<M extends StandardMessage> implements Delayed {
        private final long enter;
        private final long delayTime;
        private final M msg;

        private DelayedMessage(M msg, long delayTime) {
            this.enter = System.currentTimeMillis();
            this.delayTime = delayTime;
            this.msg = msg;
        }

        public M getMessage() {
            return msg;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert((enter + delayTime) - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public int compareTo(Delayed o) {
            return o instanceof DelayedMessage<?> dm ? msg.compareTo(((DelayedMessage<M>) dm).getMessage()) : -1;
        }
    }

    public class Worker implements Runnable {
        private final int id;
        private final ArrayDeque<M> prefetched = new ArrayDeque<>();
        private M msg;

        public Worker(int id) {
            this.id = id;
            msg = null;
        }

        @Override
        public void run() {
            try {
                process();
            } finally {
                returnPrefetched();
            }
        }

        M nextMessage(OutboundQueue<M> queue) throws InterruptedException {
            if (prefetched.isEmpty() && acceptedQueue != null) {
                int limit = dequeueBatchSize;
                if (limit > 1) {
                    queue.drainTo(prefetched, limit);
                }
            }
            M next = prefetched.pollFirst();
            return next != null ? next : queue.dequeue(200);
        }

        void returnPrefetched() {
            while ((msg = prefetched.pollFirst()) != null) {
                requeueStandaloneWork();
            }
        }

        private void process() {
            int failureCount = 0;
            while (keepOnRunning) {
                try {
                    if (isPause()) {
                        healthCheckReport = HealthCheckReport.checkAndGet(healthCheckReport, HealthCheckCode.PAUSED);
                        ApplicationLog.write(logger.atTrace(), "sleepWhileWorkerPaused", ApplicationLog.Status.SUCCESS,
                                field("worker", getFullName()));
                        sleeper.sleep(configurationProvider.getLongPrpt(_pauseSleepMs), TimeUnit.MILLISECONDS);
                        continue;
                    }
                    if (msg == null) {
                        msg = nextMessage(msgQ);
                    }
                    if (msg == null) {
                        continue;
                    }
                    OutboundProvider<?> acceptedProvider =
                            acceptedQueue != null && AbstractOutWorker.this instanceof OutboundProvider<?> provider ?
                                    provider : null;
                    if (keepOnRunning && acceptedProvider == null) {
                        applyRateLimit();
                    }
                    if (!keepOnRunning) {
                        if (acceptedQueue != null) {
                            requeueStandaloneWork();
                        } else {
                            ApplicationLog.write(logger.atInfo(), "beginWorkerRequeue", ApplicationLog.Status.SUCCESS,
                                    field("msgId", msg.msgId), field("reason", "workerStopping"), field("keepOnRunning", keepOnRunning));
                            msgQ.enqueue(msg);
                        }
                        return;
                    }
                    if (acceptedProvider == null) {
                        String stat = stats.checkGetStats();
                        if (stat != null) {
                            ApplicationLog.write(logger.atInfo(), "reportWorkerStatistics", ApplicationLog.Status.SUCCESS,
                                    field("summary", stat));
                        }
                    }
                    try {
                        Arc.container().requestContext().activate();
                        if (acceptedProvider != null) {
                            M attempt = msg;
                            String sourceId = attempt.serial;
                            // WHY: In the queue flow a preparation error must not implicitly resubmit an already polled item.
                            msg = null;
                            @SuppressWarnings("unchecked")
                            var typedProvider = (OutboundProvider<M>) acceptedProvider;
                            var completion = typedProvider.submitPrepared(attempt,
                                    (payload, ignored) -> retryThroughAccepted(payload, sourceId), attempt.rtxCnt > 0);
                            completion.whenComplete((ignored, failure) -> {
                                if (failure != null) {
                                    ApplicationLog.write(logger.atWarn(), "outboundWorker", ApplicationLog.Status.ERROR,
                                            ApplicationLog.field("sourceId", sourceId), ApplicationLog.field("worker", getFullName()),
                                            ApplicationLog.field("reason", failure.getClass().getSimpleName()));
                                }
                            });
                        } else {
                            handleMessage();
                        }
                    } finally {
                        Arc.container().requestContext().terminate();
                    }
                    msg = null;
                    failureCount = 0;
                } catch (Exception e) {
                    if (e instanceof InterruptedException || !keepOnRunning) {
                        if (msg != null) {
                            if (acceptedQueue != null) {
                                requeueStandaloneWork();
                            } else {
                                enqueueNoExceptions(msg);
                            }
                            msg = null;
                        }
                        continue;
                    }
                    failureCount++;
                    if ((failureCount - 5) % 60 == 0) {
                        workerResources.notifyError(WorkerResourceProvider.Visibility.INTERNAL,
                                "WARNING: CAUGHT EXCEPTION. FAILURE COUNT EXCEEDED THRESHOLD : <br>" + e.getMessage());
                    }
                    ApplicationLog.write(logger.atWarn().setCause(e), "runOutgoingWorker", ApplicationLog.Status.ERROR);
                    sleeper.sleep(Math.min(failureCount, 60), TimeUnit.SECONDS);
                }
            }
        }

        private void requeueStandaloneWork() {
            M pending = msg;
            msg = null;
            try {
                if (msgQ.enqueue(pending, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)) {
                    return;
                }
                ApplicationLog.write(logger.atWarn(), "outboundRequeue", ApplicationLog.Status.ERROR,
                        ApplicationLog.field("sourceId", pending.serial), ApplicationLog.field("worker", getFullName()),
                        ApplicationLog.field("reason", "workerQueueRejected"));
            } catch (RuntimeException failure) {
                ApplicationLog.write(logger.atWarn(), "outboundRequeue", ApplicationLog.Status.ERROR,
                        ApplicationLog.field("sourceId", pending.serial), ApplicationLog.field("worker", getFullName()),
                        ApplicationLog.field("reason", failure.getClass().getSimpleName()));
            }
        }

        public void handleMessage() {
            M m;
            int internalTries = 0;
            boolean enqueueInstead = false;

            do {
                internalTries++;
                m = msg;
                String originalMessageBody = doCharMap(m);
                try {
                    if (printMsgs) {
                        ApplicationLog.write(logger.atInfo(), "printWorkerMessage", ApplicationLog.Status.SUCCESS, field("message", msg));
                    }
                    checkBeforeDoMessageFilters(msg);

                    m = doMessage(id, msg);

                    if (m == null && isMessageHandlingSynchronous()) {
                        failedMsgCounter.remove(msg.msgId);
                        checkAfterDoMessageSuccessFilters(msg);
                    } else if (m != null) {
                        checkAfterDoMessageFailureFilters(m);
                    }
                } catch (FilterException fe) {
                    switch (fe.getStatusCode()) {
                        case DROP:
                            m = null;
                            break;
                        case RETRY:
                            m = (M) fe.getMessageObj();
                            internalTries = getMaxRetries() + 1;
                            break;
                        case RESCHEDULE:
                            ApplicationLog.write(logger.atWarn(), "applyWorkerFilterStatus", ApplicationLog.Status.ERROR,
                                    field("reason", "rescheduleUnsupported"), field("action", "requeue"));
                            // fall through
                        case UNKNOWN:
                        case REENQUEUE:
                        default:
                            m = (M) fe.getMessageObj();
                            internalTries = getMaxRetries() + 1;
                            enqueueInstead = true;
                            break;
                    }
                } catch (Exception e) {
                    ApplicationLog.write(logger.atError().setCause(e), "processWorkerMessage", ApplicationLog.Status.ERROR);
                } finally {
                    if (m != null) {
                        m.body = originalMessageBody;
                    }
                }
                if (m == null || m != msg || (internalTries >= getMaxRetries() && getMaxRetries() != 0)) {
                    if (m != null && !enqueueInstead) {
                        if (MessageTrace.shouldLog(configurationProvider, MessageTrace.EVENT_DELIVERY_FAILED)) {
                            ApplicationLog.write(logger.atInfo(), "deliverMessage", ApplicationLog.Status.ERROR,
                                    MessageTrace.fields(msg, field("workerThread", id), field("tries", internalTries)));
                        }
                    }
                    break;
                }

                int tries = internalTries;
                Integer retries = failedMsgCounter.putIfAbsent(m.msgId, internalTries);
                if (retries != null) {
                    tries = retries + 1;
                    failedMsgCounter.put(m.msgId, tries);
                }

                if (MessageTrace.shouldLog(configurationProvider, MessageTrace.EVENT_DELIVERY_RETRY)) {
                    ApplicationLog.write(logger.atInfo(), "deliverMessage", MessageTrace.Status.RETRY,
                            MessageTrace.fields(msg, field("workerThread", id), field("tries", tries)));
                }

                if (tries >= getMaxRetries() && getMaxRetries() != 0) {
                    break;
                }

                m = doFailDelayWorkerRetryPolicyAction(m, tries);

                if (m == null) {
                    break;
                }
            } while (true);

            handleMessageFailInWorker(String.valueOf(id), m, enqueueInstead);
        }

        public Worker setMessage(M msgPrm) {
            msg = msgPrm;
            return this;
        }
    }
}
