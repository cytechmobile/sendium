package gr.cytech.sendium.routing;

import com.google.common.base.Strings;
import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.InMemoryQueueProvider;
import gr.cytech.sendium.external.filter.FilterException;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.MessageTrace;
import gr.cytech.sendium.util.TimeUtils;
import io.quarkus.arc.DefaultBean;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import static gr.cytech.sendium.util.ApplicationLog.field;

@ApplicationScoped
@DefaultBean
public class StandardRoutingManager extends AbstractRoutingManager<StandardMessage> implements RoutingChangeListener {
    private static final Logger logger = LoggerFactory.getLogger(StandardRoutingManager.class);
    @Inject
    SendiumConfigurationHandler sendiumConfigurationHandler;
    @Inject
    InMemoryQueueProvider queueProvider;

    @Inject
    OutgoingWorkerManager outgoingSmsHandler;

    @Inject
    RoutingFileWatcher routingFileWatcher;

    @PostConstruct
    public void init() {
        sendiumConfigurationHandler.loadDefaultParams(prms);
        pause = sendiumConfigurationHandler.getBlnPrpt(_pause);
        debugRouting = sendiumConfigurationHandler.getBlnPrpt(_debugRouting);
        failedq = new ConcurrentLinkedQueue<>();
        targets = null;
    }

    public void startup(@Observes @Priority(Interceptor.Priority.APPLICATION) StartupEvent se) {
        if (routingFileWatcher.isRunning()) {
            routingFileWatcher.addRoutingChangeListener(this);
            start();
        } else {
            ApplicationLog.write(logger.atInfo(), "startRoutingManager", ApplicationLog.Status.ERROR,
                    field("reason", "routingWatcherNotRunning"));
        }
    }

    @Override
    protected boolean getConfigBoolean(String[] prop) {
        return sendiumConfigurationHandler.getBlnPrpt(prop);
    }

    @Override
    protected int getConfigInt(String[] prop) {
        return sendiumConfigurationHandler.getIntPrpt(prop);
    }

    @Override
    protected String getConfigString(String[] prop) {
        return sendiumConfigurationHandler.getPrpt(prop);
    }

    public void beforeWorkerStop(AbstractOutWorker worker) {
        if (!areWorkersStarted) {
            return;
        }
        Collection<AbstractOutWorker> workers = outgoingSmsHandler.getWorkersCopy();
        workers.remove(worker);
        parseNewRoutingTable(routingFileWatcher.getUpdatedRoutes(), workers);
    }

    public void afterWorkerStart(AbstractOutWorker worker) {
        if (areWorkersStarted) {
            Collection<AbstractOutWorker> workers = outgoingSmsHandler.getWorkersCopy();
            workers.add(worker);
            parseNewRoutingTable(routingFileWatcher.getUpdatedRoutes(), workers);
        }
    }

    public void afterStartAll() {
        parseNewRoutingTable(routingFileWatcher.getUpdatedRoutes(), outgoingSmsHandler.getWorkersCopy());
        areWorkersStarted = true;
    }

    protected void start() {
        final Instant start = Instant.now();
        parseNewRoutingTable(routingFileWatcher.getUpdatedRoutes(), outgoingSmsHandler.getWorkersCopy());
        restartExecutor();
        Instant end = Instant.now();
        ApplicationLog.write(logger.atInfo(), "startRoutingManager", ApplicationLog.Status.SUCCESS,
                field("elapsed", Duration.between(start, end)));
    }

    public void stop() {
        routingFileWatcher.removeRoutingChangeListener(this);
        keepOnRunning = false;
        restartExecutor();
        enqueueFailedToQueue();
    }

    @Override
    public void routingChange(Map<String, RoutingTable> updatedRoutes) {
        parseNewRoutingTable(updatedRoutes, outgoingSmsHandler.getWorkersCopy());
    }

    protected void parseNewRoutingTable(Map<String, RoutingTable> table, Collection<AbstractOutWorker> workers) {
        ApplicationLog.write(logger.atInfo(), "beginRoutingTableUpdate", ApplicationLog.Status.SUCCESS);
        Map<String, RoutingTable> tmpTargets = new HashMap<>();
        try {
            if (table != null) {
                tmpTargets.putAll(table);
            } else {
                tmpTargets.putAll(routingFileWatcher.getUpdatedRoutes());
            }
            if (workers == null) {
                workers = outgoingSmsHandler.getWorkersCopy();
            }

            Map<String, AbstractOutWorker> workerTargets = new HashMap<>();
            for (var worker : workers) {
                String wrkrName = worker.getFullName();
                workerTargets.put(wrkrName, worker);
                var workerInstanceName = worker.getInstanceName();
                workerTargets.put(workerInstanceName, worker);
            }

            if (!tmpTargets.containsKey(RoutingFileParser.DEFAULT_ROUTING_TABLE_NAME) ||
                    tmpTargets.get(RoutingFileParser.DEFAULT_ROUTING_TABLE_NAME) == null ||
                    tmpTargets.get(RoutingFileParser.DEFAULT_ROUTING_TABLE_NAME).rules == null ||
                    tmpTargets.get(RoutingFileParser.DEFAULT_ROUTING_TABLE_NAME).rules.isEmpty()) {
                throw new Exception("no default routing table in new targets! " + tmpTargets);
            }
            targets = new RoutingTargets(tmpTargets, workerTargets);
            ApplicationLog.write(logger.atInfo(), "updateRoutingTable", ApplicationLog.Status.SUCCESS);
        } catch (Exception e) {
            ApplicationLog.write(logger.atInfo().setCause(e), "updateRoutingTable", ApplicationLog.Status.ERROR);
        }
    }

    @Override
    protected StandardMessage getNextMessageToRoute() throws InterruptedException {
        var routerQueue = queueProvider.getRouterQueue();
        if (routerQueue != null) {
            return routerQueue.dequeue(200);
        }
        return null;
    }

    @Override
    protected void enqueueToRouterQueue(StandardMessage msg) throws InterruptedException {
        queueProvider.getRouterQueue().enqueue(msg);
    }

    private void handleMessageFailure(StandardMessage msg, Exception e) {
        if (msg != null) {
            if (msg.rtxCnt > 0) {
                TimeUtils.sleep(100, TimeUnit.MILLISECONDS);
            }
            msg.rtxCnt++;
        }
        ApplicationLog.write(logger.atError().setCause(e), "routeMessage", ApplicationLog.Status.ERROR, MessageTrace.fields(msg));
    }

    @Override
    protected void handleMessageUnexpectedFailure(StandardMessage msg, Throwable e) {
        if (msg != null) {
            failedq.add(msg);
            ApplicationLog.write(logger.atError(), "routeMessage", ApplicationLog.Status.ERROR,
                    MessageTrace.fields(msg, field("action", "moveToFailedQueue"), field("failureType", e.getClass().getName()),
                            field("requeueSetting", _enqueueFailedRouting[0])));
        }
    }

    /** Resolves one Accepted destination and rejects copied routes. */
    public RoutingLookupResult lookupForLifecycle(StandardMessage message) throws IOException {
        if (targets == null) {
            throw new IllegalStateException("outboundDispatch|error|reason:routingTargetsUnavailable");
        }
        return lookupRoutingForMessage(message, targets.defaultTable, true);
    }

    @Override
    protected RoutingLookupResult lookupRoutingForMessage(StandardMessage pMsg, RoutingTable table) throws IOException {
        return lookupRoutingForMessage(pMsg, table, false);
    }

    private RoutingLookupResult lookupRoutingForMessage(StandardMessage pMsg, RoutingTable table,
                                                       boolean rejectCopied) throws IOException {
        if (pMsg == null || table == null || table.rules == null || table.rules.isEmpty()) {
            return RoutingLookupResult.EMPTY_RESULT;
        }
        var result = new RoutingLookupResult(new ArrayList<>(), false);
        final var originalNextTarget = pMsg.nextTarget;
        for (var route : table.rules) {

            if (!route.matches(pMsg, getTargets().getWorker(route.getTarget()))) {
                if (debugRouting) {
                    ApplicationLog.write(logger.atInfo(), "evaluateRoutingRule", ApplicationLog.Status.SUCCESS,
                            field("serial", pMsg.serial), field("target", route.getTarget()), field("matched", false));
                }
                continue;
            }
            if (rejectCopied && route.isCopied()) {
                throw new UnsupportedOperationException("outboundDispatch|error|reason:copiedRouteUnsupported");
            }
            if (debugRouting) {
                ApplicationLog.write(logger.atInfo(), "evaluateRoutingRule", ApplicationLog.Status.SUCCESS,
                        field("serial", pMsg.serial), field("target", route.getTarget()), field("matched", true));
            }
            result.mergeRoutingLookupResult(rejectCopied ? getRoutingLookupResultFromRouteForNormal(route, pMsg, true) :
                    getRoutingLookupResultFromRouteForNormal(route, pMsg));

            if (result.hasReachedLast()) {
                if (pMsg.rtxCnt == 0 && !Strings.isNullOrEmpty(pMsg.nextTarget) && pMsg.nextTarget.equals(Strings.nullToEmpty(originalNextTarget))) {
                    ApplicationLog.write(logger.atWarn(), "routeMessage", ApplicationLog.Status.ERROR,
                            MessageTrace.fields(pMsg, field("reason", "unchangedNextTarget"), field("action", NO_MORE_TARGETS)));
                    pMsg.nextTarget = NO_MORE_TARGETS;
                }
                return result;
            }

            if (debugRouting) {
                ApplicationLog.write(logger.atInfo(), "resolveRoutingTarget", ApplicationLog.Status.ERROR,
                        field("serial", pMsg.serial), field("target", route.getTarget()), field("reason", "noFinalTarget"));
            }
        }
        return result;
    }

    public RoutingLookupResult getRoutingLookupResultFromRouteForNormal(
            RoutingRule route, StandardMessage pMsg) throws IOException {
        return getRoutingLookupResultFromRouteForNormal(route, pMsg, false);
    }

    private RoutingLookupResult getRoutingLookupResultFromRouteForNormal(
            RoutingRule route, StandardMessage pMsg, boolean rejectCopied) throws IOException {
        final String targetName = route.getTarget();
        final var targetTable = getTargets().getTable(targetName);
        final var targetWorker = targetTable != null ? null : getTargets().getWorker(targetName);

        if (targetTable == null && targetWorker == null) {
            if (debugRouting) {
                ApplicationLog.write(logger.atInfo(), "resolveRoutingTarget", ApplicationLog.Status.ERROR,
                        field("target", targetName), field("reason", "unknownTarget"));
            }
            return RoutingLookupResult.EMPTY_RESULT;
        }

        if (targetWorker != null) {
            if (targetWorker.isFilter()) {
                applyFilterToMessage(targetWorker, pMsg);
                return RoutingLookupResult.EMPTY_RESULT;
            } else if (!targetWorker.acceptsMessages()) {
                if (debugRouting) {
                    ApplicationLog.write(logger.atInfo(), "resolveRoutingTarget", ApplicationLog.Status.ERROR,
                            field("target", targetName), field("reason", "workerNotAcceptingMessages"));
                }
                return RoutingLookupResult.EMPTY_RESULT;
            }

            return new RoutingLookupResult(Collections.singletonList(targetWorker), !route.isCopied());
        }
        return rejectCopied ? lookupRoutingForMessage(pMsg, targetTable, true) : lookupRoutingForMessage(pMsg, targetTable);
    }

    private void applyFilterToMessage(AbstractOutWorker filter, StandardMessage pMsg) throws IOException {
        try {
            filter.doFilter(AbstractOutWorker.FilterLifecyclePhase.DURING_ROUTING, pMsg);
        } catch (FilterException fe) {
            if (logger.isDebugEnabled()) {
                ApplicationLog.write(logger.atDebug(), "inspectRoutingFilter", ApplicationLog.Status.SUCCESS,
                        field("filter", filter.getFullName()), field("statusCode", fe.getStatusCode()),
                        field("serial", pMsg.serial));
            }
            switch (fe.getStatusCode()) {
                case MODIFIED:
                case UNCHANGED:
                    return;
                case DROP:
                case REENQUEUE:
                case RESCHEDULE:
                case UNKNOWN:
                default:
                    throw fe;
            }
        }
    }

    public RoutingTargets getTargets() {
        return targets;
    }

    public void beforeStopAll() {
        areWorkersStarted = false;
    }

}
