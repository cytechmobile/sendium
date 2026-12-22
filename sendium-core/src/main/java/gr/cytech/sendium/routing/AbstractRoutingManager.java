package gr.cytech.sendium.routing;

import gr.cytech.sendium.conf.PropertyChangeEvent;
import gr.cytech.sendium.conf.PropertyChangeListener;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.external.filter.FilterException;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.MessageTrace;
import gr.cytech.sendium.util.TimeUtils;
import io.quarkus.arc.Arc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static gr.cytech.sendium.util.ApplicationLog.field;

public abstract class AbstractRoutingManager<M extends StandardMessage> implements PropertyChangeListener {
    public static final String NO_MORE_TARGETS = "noMoreTargets";
    public static final String[][] prms = {
            {"outSms.routing.debug", "false"}
            , {"outSms.pause", "false"}
            , {"outSms.routing.threads", "1"}
            , {"outSms.printFailedRouting", "false"}
            , {"outSms.enqueueFailedRouting", "false"}
    };
    public static final String[] _debugRouting = prms[0];
    public static final String[] _pause = prms[1];
    public static final String[] _routingThreads = prms[2];
    public static final String[] _printFailedRouting = prms[3];
    public static final String[] _enqueueFailedRouting = prms[4];

    private static final ApplicationLog.Outcome ROUTING_MISS = () -> "miss";

    protected final Logger logger = LoggerFactory.getLogger(getClass());

    protected ExecutorService routingExecutor;
    protected List<Router> routerJobs;
    protected volatile boolean areWorkersStarted = false;
    protected ConcurrentLinkedQueue<M> failedq = new ConcurrentLinkedQueue<>();
    protected volatile boolean keepOnRunning = true;
    protected volatile int routingExecutorVersion;
    protected boolean debugRouting;
    protected boolean pause;
    protected RoutingTargets targets;

    protected abstract M getNextMessageToRoute() throws InterruptedException;

    protected abstract void enqueueToRouterQueue(M msg) throws InterruptedException;

    protected abstract RoutingLookupResult lookupRoutingForMessage(M pMsg, RoutingTable table) throws IOException;

    protected abstract void handleMessageUnexpectedFailure(M msg, Throwable e);

    protected abstract boolean getConfigBoolean(String[] prop);

    protected abstract int getConfigInt(String[] prop);

    protected abstract String getConfigString(String[] prop);

    @Override
    public void propertyChange(PropertyChangeEvent evt) {
        String key = evt.getKey();
        if (key.equals(_debugRouting[0])) {
            debugRouting = getConfigBoolean(_debugRouting);
        } else if (key.equals(_pause[0])) {
            pause = getConfigBoolean(_pause);
        } else if (key.equals(_routingThreads[0])) {
            restartExecutor();
        } else if (key.equals(_printFailedRouting[0])) {
            if (getConfigBoolean(_printFailedRouting)) {
                ApplicationLog.write(logger.atWarn(), "inspectFailedRouting", ApplicationLog.Status.SUCCESS,
                        field("failedCount", failedq.size()));
                for (M m : failedq) {
                    if (logger.isDebugEnabled()) {
                        ApplicationLog.write(logger.atDebug(), "inspectFailedRouting", ApplicationLog.Status.SUCCESS,
                                MessageTrace.fields(m));
                    }
                }
            }
        } else if (key.equals(_enqueueFailedRouting[0])) {
            if (getConfigBoolean(_enqueueFailedRouting)) {
                ApplicationLog.write(logger.atDebug(), "requestFailedRoutingRequeue", ApplicationLog.Status.SUCCESS,
                        field("setting", key));
                enqueueFailedToQueue();
            }
        }
    }

    protected synchronized void restartExecutor() {
        routingExecutorVersion++;
        if (routingExecutor != null) {
            routingExecutor.shutdown();
            try {
                boolean ok = routingExecutor.awaitTermination(10, TimeUnit.SECONDS);
                if (!ok) {
                    ApplicationLog.write(logger.atWarn(), "awaitRoutingExecutorShutdown", ApplicationLog.Status.ERROR,
                            field("reason", "waitTimedOut"), field("timeoutSeconds", 10));
                }
            } catch (Exception e) {
                ApplicationLog.write(logger.atWarn().setCause(e), "awaitRoutingExecutorShutdown", ApplicationLog.Status.ERROR);
            }
            routingExecutor = null;
        }
        if (!keepOnRunning) {
            return;
        }
        int routingThreads = getConfigInt(_routingThreads);
        final List<Router> newRouters = new ArrayList<>(routingThreads);
        routingExecutor = Executors.newFixedThreadPool(routingThreads, Thread.ofPlatform().name("Router-" + routingExecutorVersion + "-", 1).factory());
        for (int i = 0; i < routingThreads; i++) {
            var router = new Router(routingExecutorVersion);
            routingExecutor.submit(router);
            newRouters.add(router);
        }
        routerJobs = newRouters;
    }

    public void enqueueFailedToQueue() {
        if (failedq.isEmpty()) {
            return;
        }
        while (!failedq.isEmpty()) {
            var m = failedq.poll();
            if (m == null) {
                break;
            }
            try {
                enqueueToRouterQueue(m);
            } catch (Exception e) {
                TimeUtils.sleep(100, TimeUnit.MILLISECONDS);
                ApplicationLog.write(logger.atWarn().setCause(e), "requeueFailedRouting", ApplicationLog.Status.ERROR);
                failedq.add(m);
            }
        }
    }

    protected void reEnqueueMessage(M msg) {
        while (msg != null) {
            try {
                enqueueToRouterQueue(msg);
                msg = null;
            } catch (InterruptedException ie) {
                // WHY: Leave the message pending so an interrupted enqueue can be retried.
            }
        }
    }

    public void getNextMessageInQueueAndRoute() {
        M msg = null;
        try {
            msg = getNextMessageToRoute();
            if (msg == null) {
                return;
            }

            if (pause) {
                reEnqueueMessage(msg);
                msg = null;
                return;
            }
            RoutingLookupResult result = lookupRoutingForMessage(msg, targets.defaultTable);
            boolean sent = sendMessageToTargets(msg, result);
            if (sent) {
                msg = null;
            } else {
                if (MessageTrace.shouldLog(getConfigString(MessageTrace.TRACE_MODE), MessageTrace.EVENT_ROUTING_MISS)) {
                    ApplicationLog.write(logger.atWarn(), "routeMessage", ROUTING_MISS,
                            MessageTrace.fields(msg, field("action", "requeue")));
                }
                TimeUtils.sleep(100, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ie) {
            ApplicationLog.write(logger.atWarn().setCause(ie), "routeMessage", ApplicationLog.Status.ERROR,
                    MessageTrace.fields(msg, field("reason", "interrupted")));
        } catch (FilterException fe) {
            switch (fe.getStatusCode()) {
                case DROP:
                    if (MessageTrace.shouldLog(getConfigString(MessageTrace.TRACE_MODE), MessageTrace.EVENT_DROPPED)) {
                        ApplicationLog.write(logger.atInfo(), "filterMessage", MessageTrace.Status.DROPPED,
                                MessageTrace.fields(msg, field("filter", fe.getFilter().getFullName()), field("reason", fe.getMessage())));
                    }
                    msg = null;
                    break;
                case RESCHEDULE:
                    ApplicationLog.write(logger.atWarn(), "applyRoutingFilterStatus", ApplicationLog.Status.ERROR,
                            field("statusCode", fe.getStatusCode()), field("reason", "rescheduleUnsupported"), field("action", "requeue"));
                    break;
                case RETRY:
                    if (msg != null) {
                        msg.rtxCnt++;
                    }
                    break;
                case REENQUEUE:
                    break;
                case UNKNOWN:
                    ApplicationLog.write(logger.atWarn(), "applyRoutingFilterStatus", ApplicationLog.Status.ERROR,
                            field("statusCode", fe.getStatusCode()), field("reason", "unknownStatus"), field("action", "requeue"));
                    break;
                default:
                    ApplicationLog.write(logger.atWarn(), "applyRoutingFilterStatus", ApplicationLog.Status.ERROR,
                            field("statusCode", fe.getStatusCode()), field("reason", "invalidStatus"), field("action", "requeue"));
            }
        } catch (Exception e) {
            handleMessageFailure(msg, e);
            if (msg != null && msg.rtxCnt > 50) {
                handleMessageUnexpectedFailure(msg, e);
                msg = null;
            }
        } catch (Throwable e) {
            handleMessageUnexpectedFailure(msg, e);
            msg = null;
        } finally {
            reEnqueueMessage(msg);
        }
    }

    @SuppressWarnings("unchecked")
    public boolean sendMessageToTargets(M msg, RoutingLookupResult result) throws InterruptedException {
        int destCnt = result.getDestinations().size();
        if (destCnt > 0) {
            for (var target : result.getDestinations()) {
                if (debugRouting) {
                    ApplicationLog.write(logger.atInfo(), "inspectRouteTarget", ApplicationLog.Status.SUCCESS,
                            MessageTrace.fields(msg, field("target", target.getFullName())));
                }
                if (MessageTrace.shouldLog(getConfigString(MessageTrace.TRACE_MODE), MessageTrace.EVENT_ROUTED)) {
                    ApplicationLog.write(logger.atInfo(), "routeMessage", ApplicationLog.Status.SUCCESS,
                            MessageTrace.fields(msg, field("target", target.getFullName())));
                }
                ((AbstractOutWorker<M>) target).enqueue(msg);
            }
            return true;
        }
        return false;
    }

    private void handleMessageFailure(M msg, Exception e) {
        if (msg != null) {
            if (msg.rtxCnt > 0) {
                TimeUtils.sleep(100, TimeUnit.MILLISECONDS);
            }
            msg.rtxCnt++;
        }
        ApplicationLog.write(logger.atError().setCause(e), "routeMessage", ApplicationLog.Status.ERROR, MessageTrace.fields(msg));
    }

    public static class RoutingTargets {
        public final Map<String, RoutingTable> routingTables;
        public final Map<String, AbstractOutWorker> workers;
        public final RoutingTable defaultTable;

        public RoutingTargets(Map<String, RoutingTable> tables, Map<String, AbstractOutWorker> workers) {
            this.routingTables = tables;
            this.workers = workers;
            this.defaultTable = routingTables.get("default");
        }

        public RoutingTable getTable(String target) {
            return routingTables.get(target);
        }

        public AbstractOutWorker getWorker(String target) {
            return workers.get(target);
        }
    }

    public class Router implements Runnable {
        public final int version;
        public boolean currentRouterPaused;

        public Router(int version) {
            this.version = version;
            this.currentRouterPaused = true;
        }

        @Override
        public void run() {
            while (keepOnRunning && !areWorkersStarted) {
                TimeUtils.sleep(1, TimeUnit.SECONDS);
            }

            currentRouterPaused = false;
            while (keepOnRunning && version == routingExecutorVersion) {
                if (pause) {
                    ApplicationLog.write(logger.atInfo(), "pauseRouter", ApplicationLog.Status.SUCCESS);
                    currentRouterPaused = true;
                    do {
                        TimeUtils.sleep(1, TimeUnit.SECONDS);
                    } while (pause && keepOnRunning);
                    if (!pause) {
                        currentRouterPaused = false;
                        ApplicationLog.write(logger.atInfo(), "resumeRouter", ApplicationLog.Status.SUCCESS);
                    }
                    continue;
                }
                try {
                    Arc.container().requestContext().activate();
                    getNextMessageInQueueAndRoute();
                } finally {
                    Arc.container().requestContext().terminate();
                }
            }
            ApplicationLog.write(logger.atDebug(), "stopRouter", ApplicationLog.Status.SUCCESS);
        }
    }
}
