package gr.cytech.sendium.routing;

import com.google.common.base.Strings;
import com.google.common.collect.Lists;
import gr.cytech.sendium.conf.PropertyChangeEvent;
import gr.cytech.sendium.conf.PropertyChangeListener;
import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.InMemoryQueueProvider;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.smpp.server.SmppServerWorker;
import gr.cytech.sendium.core.smpp.server.StandardSmppServerMessageStore;
import gr.cytech.sendium.core.worker.StandardMessageTracker;
import gr.cytech.sendium.core.worker.WorkerType;
import gr.cytech.sendium.external.WorkerResourceProvider;
import gr.cytech.sendium.external.filter.InMessageFiltering;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.TimeUtils;
import io.quarkus.arc.ClientProxy;
import io.quarkus.arc.DefaultBean;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Typed;
import jakarta.enterprise.util.AnnotationLiteral;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.interceptor.Interceptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static gr.cytech.sendium.util.ApplicationLog.field;

@ApplicationScoped
@DefaultBean
@Typed(OutgoingWorkerManager.class)
public class StandardOutgoingWorkerHandler implements PropertyChangeListener, OutgoingWorkerManager {
    private static final Logger logger = LoggerFactory.getLogger(StandardOutgoingWorkerHandler.class);

    @Inject
    @Any
    Instance<AbstractOutWorker<StandardMessage>> availableWorkers;

    @Inject
    SendiumConfigurationHandler configurationHandler;
    @Inject
    InMemoryQueueProvider queueProvider;
    @Inject
    WorkerResourceProvider workerResourceProvider;
    @Inject
    StandardRoutingManager routingManager;
    @Inject
    OutgoingWorkerManager activeManager;

    private Map<String, AbstractOutWorker> outSmsWorkers;
    private Pattern instancePattern;
    private Matcher instanceMatcher;
    private Matcher filtersMatcher;
    private Queue<StandardMessage> acceptedQueue;

    public StandardOutgoingWorkerHandler() {
        outSmsWorkers = new ConcurrentHashMap<>();
    }

    @Inject
    void bindAcceptedQueue(@Named("accepted") Instance<Queue<StandardMessage>> queues) {
        if (!queues.isUnsatisfied()) {
            acceptedQueue = queues.get();
        }
    }

    @PostConstruct
    public void init() {
        outSmsWorkers = new ConcurrentHashMap<>(128);
        instancePattern = Pattern.compile("outSms.instance.([^.]*).enable");
        instanceMatcher = instancePattern.matcher("");
        filtersMatcher = Pattern.compile("outSms.instance.([^.]*).filters.([^.]*)").matcher("");
    }

    public void startup(@Observes @Priority(Interceptor.Priority.APPLICATION) StartupEvent se) {
        Object actualActiveInstance = ClientProxy.unwrap(activeManager);
        if (actualActiveInstance != this) {
            ApplicationLog.write(logger.atInfo(), "detectExtendedOutgoingWorkerManager", ApplicationLog.Status.SUCCESS,
                    field("action", "skipStandardStartup"));
            return;
        }
        configurationHandler.addPropertyChangeListener(this);
        startAllWorkersSync();
    }

    void onStop(@Observes ShutdownEvent ev) {
        stop();
    }

    public boolean stop() {
        configurationHandler.removePropertyChangeListener(this);
        stopAllWorkers();
        return true;
    }

    @Override
    public void propertyChange(PropertyChangeEvent propertyChangeEvent) {
        String key = propertyChangeEvent.getKey();
        if (instanceMatcher.reset(key).matches()) {
            startStopWorker(instanceMatcher.group(1), Boolean.parseBoolean(propertyChangeEvent.getNewValue()));
            parseAndSetFiltersListsFor(null);
        } else if (filtersMatcher.reset(key).matches()) {
            List<String> workers = new ArrayList<>();
            workers.add(filtersMatcher.group(1));
            parseAndSetFiltersListsFor(workers);
        }
    }

    protected void startAllWorkersSync() {
        final Instant start = Instant.now();
        searchAndStartAllInstances();
        notifyAfterStartAll();
        Instant end = Instant.now();
        ApplicationLog.write(logger.atInfo(), "initializeOutgoingWorkers", ApplicationLog.Status.SUCCESS,
                field("elapsed", Duration.between(start, end)));
    }

    private void searchAndStartAllInstances() {
        List<String> startWorkersList = getAllEnabledWorkersFromConfiguration();

        try (var ex = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("StandardOutgoingWorkerHandler-Start-", 1).factory())) {
            List<Future<?>> startFutures = new ArrayList<>(startWorkersList.size());
            for (String workerName : startWorkersList) {
                startFutures.add(ex.submit(() -> startStopWorker(workerName, true)));
            }
            for (int i = 0; i < startFutures.size(); i++) {
                var f = startFutures.get(i);
                try {
                    f.get(60000, TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    ApplicationLog.write(logger.atWarn().setCause(e), "awaitOutgoingWorkerStart", ApplicationLog.Status.ERROR,
                            field("instance", startWorkersList.get(i)));
                }
            }
        }
        parseAndSetFiltersListsFor(startWorkersList);
    }

    private List<String> getAllEnabledWorkersFromConfiguration() {
        List<String> enabledWorkers = new ArrayList<>();
        var confKeys = configurationHandler.getAllKeysReadOnly();
        // WHY: Matchers are mutable and not thread-safe, so each lookup needs its own matcher.
        Matcher matcher = instancePattern.matcher("");
        for (String key : confKeys) {
            if (matcher.reset(key).matches()) {
                if (configurationHandler.getBlnPrpt(key)) {
                    enabledWorkers.add(matcher.group(1));
                }
            }
        }
        return enabledWorkers;
    }

    private void startStopWorker(String instName, boolean enable) {
        ApplicationLog.write(logger.atInfo(), "requestOutgoingWorkerState", ApplicationLog.Status.SUCCESS,
                field("enabled", enable), field("instance", instName), field("thread", Thread.currentThread().getName()));
        AbstractOutWorker worker = outSmsWorkers.get(instName);
        if (enable) {
            if (worker == null) {
                var type = configurationHandler.getPrpt("outSms.instance." + instName + ".type");
                if (Strings.isNullOrEmpty(type)) {
                    ApplicationLog.write(logger.atError(), "startOutgoingWorker", ApplicationLog.Status.ERROR,
                            field("instance", instName), field("reason", "missingType"));
                    return;
                }
                var winst = startWorker(instName, type);
                if (winst != null) {
                    outSmsWorkers.put(instName, winst);
                }
            } else {
                ApplicationLog.write(logger.atWarn(), "startOutgoingWorker", ApplicationLog.Status.ERROR,
                        field("instance", instName), field("reason", "alreadyRunning"));
            }
        } else {
            if (worker == null) {
                ApplicationLog.write(logger.atWarn(), "stopOutgoingWorker", ApplicationLog.Status.ERROR,
                        field("instance", instName), field("reason", "unknownWorker"));
            } else {
                stopWorker(worker);
            }
        }
    }

    protected AbstractOutWorker<StandardMessage> startWorker(String instName, String workerTypeString) {
        AbstractOutWorker<StandardMessage> worker;
        try {
            WorkerTypeLiteral literal = new WorkerTypeLiteral(workerTypeString.toLowerCase());
            Instance<AbstractOutWorker<StandardMessage>> selectedWorker = availableWorkers.select(literal);
            if (selectedWorker.isUnsatisfied()) {
                ApplicationLog.write(logger.atError(), "startOutgoingWorker", ApplicationLog.Status.ERROR,
                        field("workerType", workerTypeString), field("reason", "unknownType"));
                return null;
            }
            worker = selectedWorker.get();
            worker.setupInstance(configurationHandler, instName, queueProvider.getRouterQueue());
            if (acceptedQueue != null) {
                worker.setAcceptedQueue(acceptedQueue);
            }
            worker.init(workerResourceProvider, new StandardMessageTracker(worker));
            if (SmppServerWorker.TYPE_SMPP_SERVER.equals(worker.getType())) {
                var smppServer = (SmppServerWorker<StandardMessage>) worker;
                smppServer.setMessageStore(new StandardSmppServerMessageStore(smppServer));
            }
        } catch (Exception e) {
            ApplicationLog.write(logger.atError().setCause(e), "startOutgoingWorker", ApplicationLog.Status.ERROR,
                    field("workerType", workerTypeString), field("instance", instName));
            return null;
        }

        ApplicationLog.write(logger.atInfo(), "beginOutgoingWorkerStart", ApplicationLog.Status.SUCCESS,
                field("worker", worker.getFullName()));
        worker.start();

        if (worker.isKeepOnRunning()) {
            notifyAfterWorkerStart(worker);
            return worker;
        }

        ApplicationLog.write(logger.atWarn(), "startOutgoingWorker", ApplicationLog.Status.ERROR,
                field("worker", worker.getFullName()), field("reason", "notRunning"));
        return null;
    }

    protected void stopAllWorkers() {
        ApplicationLog.write(logger.atInfo(), "beginOutgoingWorkerShutdown", ApplicationLog.Status.SUCCESS);
        notifyBeforeStopAll();
        stopWorkers();
    }

    private void stopWorkers() {
        try (var ex = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("StandardOutgoingWorkerHandler-Stop-", 1).factory())) {
            List<Future<?>> stopFutures = new ArrayList<>(outSmsWorkers.size());
            List<String> stopWorkers = new ArrayList<>(outSmsWorkers.size());
            for (AbstractOutWorker worker : outSmsWorkers.values()) {
                stopWorkers.add(worker.getFullName());
                stopFutures.add(ex.submit(() -> stopWorker(worker, false)));
            }

            for (int i = 0; i < stopFutures.size(); i++) {
                Future<?> f = stopFutures.get(i);
                try {
                    f.get(60000, TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    ApplicationLog.write(logger.atWarn().setCause(e), "awaitOutgoingWorkerStop", ApplicationLog.Status.ERROR,
                            field("worker", stopWorkers.get(i)));
                }
            }
        }
    }

    private void notifyBeforeStopAll() {
        try {
            routingManager.beforeStopAll();
        } catch (Throwable t) {
            ApplicationLog.write(logger.atWarn().setCause(t), "notifyRoutingManager", ApplicationLog.Status.ERROR,
                    field("event", "beforeStopAll"));
        }
    }

    private void notifyAfterStartAll() {
        try {
            routingManager.afterStartAll();
        } catch (Throwable t) {
            ApplicationLog.write(logger.atWarn().setCause(t), "notifyRoutingManager", ApplicationLog.Status.ERROR,
                    field("event", "afterStartAll"));
        }
    }

    private void stopWorker(AbstractOutWorker worker) {
        stopWorker(worker, true);
    }

    private void stopWorker(AbstractOutWorker worker, boolean runtimeRemoval) {
        final long start = System.currentTimeMillis();
        ApplicationLog.write(logger.atDebug(), "prepareOutgoingWorkerStop", ApplicationLog.Status.SUCCESS,
                field("worker", worker.getFullName()), field("thread", Thread.currentThread().getName()));
        notifyBeforeWorkerStop(worker);
        ApplicationLog.write(logger.atInfo(), "beginOutgoingWorkerStop", ApplicationLog.Status.SUCCESS,
                field("worker", worker.getFullName()));
        try {
            worker.stop();
        } catch (Exception e) {
            ApplicationLog.write(logger.atWarn().setCause(e), "stopOutgoingWorker", ApplicationLog.Status.ERROR,
                    field("worker", worker.getFullName()));
        }
        outSmsWorkers.remove(worker.getInstanceName());
        if (runtimeRemoval) {
            worker.dequeueAllToRouter();
        }
        ApplicationLog.write(logger.atDebug(), "finishOutgoingWorkerStopAttempt", ApplicationLog.Status.SUCCESS,
                field("worker", worker.getFullName()), field("thread", Thread.currentThread().getName()),
                field("elapsedMs", System.currentTimeMillis() - start));
    }

    private void parseAndSetFiltersListsFor(List<String> workers) {
        if (workers == null) {
            workers = getAllEnabledWorkersFromConfiguration();
        }

        for (String workerName : workers) {
            AbstractOutWorker worker = outSmsWorkers.get(workerName);
            if (worker != null && !worker.isFilter()) {
                worker.setBeforeDoMsgFilters(parseFilters(worker, worker.getBeforeDoMsgFiltersList()));
                worker.setAfterDoMsgSuccessFilters(parseFilters(worker, worker.getAfterDoMsgSuccessFiltersList()));
                worker.setAfterDoMsgFailureFilters(parseFilters(worker, worker.getAfterDoMsgFailureFiltersList()));

                if (worker instanceof InMessageFiltering imf) {
                    imf.setBeforeInsertMessageFilters(parseFilters(worker, imf.getBeforeInsertMessageFiltersList()));
                }
            }
        }
    }

    private List<AbstractOutWorker> parseFilters(AbstractOutWorker worker, String filtersProperty) {
        List<AbstractOutWorker> filters = new ArrayList<>();
        try {
            List<String> filtersInstanceNames = getFilterInstanceNamesFromFiltersDefinition(filtersProperty);
            for (String filterName : filtersInstanceNames) {
                try {
                    AbstractOutWorker filter = outSmsWorkers.get(filterName);
                    if (filter == null) {
                        ApplicationLog.write(logger.atWarn(), "configureOutgoingWorkerFilter", ApplicationLog.Status.ERROR,
                                field("worker", worker.getFullName()), field("filter", filterName), field("reason", "unknownFilter"));
                    } else if (!filter.isFilter()) {
                        ApplicationLog.write(logger.atWarn(), "configureOutgoingWorkerFilter", ApplicationLog.Status.ERROR,
                                field("worker", worker.getFullName()), field("filter", filterName), field("reason", "notAFilter"));
                    } else {
                        filters.add(filter);
                        ApplicationLog.write(logger.atDebug(), "configureOutgoingWorkerFilter", ApplicationLog.Status.SUCCESS,
                                field("worker", worker.getFullName()), field("filter", filter.getFullName()));
                    }
                } catch (Exception ex) {
                    ApplicationLog.write(logger.atWarn().setCause(ex), "configureOutgoingWorkerFilter", ApplicationLog.Status.ERROR,
                            field("worker", worker.getFullName()), field("filter", filterName));
                }
            }
        } catch (Exception ex) {
            ApplicationLog.write(logger.atWarn().setCause(ex), "configureOutgoingWorkerFilters", ApplicationLog.Status.ERROR,
                    field("worker", worker.getFullName()));
        }

        return filters.isEmpty() ? null : filters;
    }

    private List<String> getFilterInstanceNamesFromFiltersDefinition(String definition) {
        if (Strings.isNullOrEmpty(definition)) {
            return List.of();
        }

        return Arrays.stream(definition.split(",")).map(String::trim)
                .map(filterFullName -> filterFullName.split("\\."))
                .filter(splitVals -> splitVals.length == 2)
                .map(splitVal -> splitVal[1])
                .collect(Collectors.toList());
    }

    private void notifyBeforeWorkerStop(AbstractOutWorker worker) {
        try {
            routingManager.beforeWorkerStop(worker);
        } catch (Throwable t) {
            ApplicationLog.write(logger.atWarn().setCause(t), "notifyRoutingManager", ApplicationLog.Status.ERROR,
                    field("event", "beforeWorkerStop"), field("worker", worker.getFullName()));
        }
    }

    private void notifyAfterWorkerStart(AbstractOutWorker worker) {
        try {
            routingManager.afterWorkerStart(worker);
        } catch (Throwable t) {
            ApplicationLog.write(logger.atWarn().setCause(t), "notifyRoutingManager", ApplicationLog.Status.ERROR,
                    field("event", "afterWorkerStart"), field("worker", worker.getFullName()));
        }
    }

    public Collection<AbstractOutWorker> getWorkersCopy() {
        while (true) {
            try {
                return Lists.newArrayList(outSmsWorkers.values());
            } catch (Exception e) {
                ApplicationLog.write(logger.atWarn().setCause(e), "listOutgoingWorkers", ApplicationLog.Status.ERROR,
                        field("action", "retry"));
                TimeUtils.sleep(500, TimeUnit.MILLISECONDS);
            }
        }
    }

    public Map<String, AbstractOutWorker> getWorkers() {
        return outSmsWorkers;
    }

    // WHY: CDI needs an annotation literal for dynamic lookup by annotation value.
    public static class WorkerTypeLiteral extends AnnotationLiteral<WorkerType> implements WorkerType {
        private final String value;

        public WorkerTypeLiteral(String value) {
            this.value = value;
        }

        @Override
        public String value() {
            return value;
        }
    }
}
