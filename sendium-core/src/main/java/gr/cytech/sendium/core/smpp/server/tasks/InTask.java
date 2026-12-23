package gr.cytech.sendium.core.smpp.server.tasks;

import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.pdu.SubmitSmResp;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.smpp.server.InEvent;
import gr.cytech.sendium.core.smpp.server.SmppServerWorker;
import gr.cytech.sendium.core.smpp.util.SmppServerUtil;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.MessageTrace;
import gr.cytech.sendium.util.TimeUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static gr.cytech.sendium.util.ApplicationLog.field;

public class InTask<M extends StandardMessage> implements Runnable {
    private static final Logger logger = LoggerFactory.getLogger(InTask.class);
    private final SmppServerWorker<M> worker;
    private final LinkedBlockingQueue<InEvent<M>> inEventsQueue;
    private boolean keepOnRunning;
    private boolean pause;
    private List<InEvent<M>> pendingEvents;
    private List<InEvent<M>> notifyFailure;

    public InTask(SmppServerWorker<M> worker) {
        this.worker = worker;
        this.inEventsQueue = worker.getInEventQueue();

        this.pendingEvents = new ArrayList<>();
        this.notifyFailure = new ArrayList<>();

        keepOnRunning = true;
        pause = false;
    }

    @Override
    public void run() {
        while (keepOnRunning) {
            try {
                if (pause) {
                    ApplicationLog.write(logger.atWarn(), "pausingProcessing", ApplicationLog.Status.SUCCESS);

                    do {
                        TimeUtils.sleep(100, TimeUnit.MILLISECONDS);
                    } while (pause && keepOnRunning);

                    if (!pause) {
                        ApplicationLog.write(logger.atWarn(), "resumingProcessing", ApplicationLog.Status.SUCCESS);
                    }
                    continue;
                }
                processEvents();
            } catch (Exception ex) {
                ApplicationLog.write(logger.atError().setCause(ex), "processSmppIngressEvents", ApplicationLog.Status.ERROR);
            }
        }
    }

    public void die() {
        keepOnRunning = false;
    }

    public void processEvents() {
        int currentBatchSize = 0;
        var messageStore = worker.getMessageStore();
        if (messageStore == null) {
            return;
        }
        int maxBatchSize = messageStore.getInsertBatchSize();
        long maxWaitPeriod = messageStore.getInsertBatchPeriod();
        long start = System.currentTimeMillis();
        long remainingTime;

        do {
            remainingTime = start + maxWaitPeriod - System.currentTimeMillis();
            InEvent ine = null;
            try {
                ine = inEventsQueue.poll(remainingTime, TimeUnit.MILLISECONDS);
                if (ine != null) {
                    processInEvent(ine);
                    currentBatchSize++;
                }
            } catch (InterruptedException e) {
                ApplicationLog.write(logger.atWarn().setCause(e), "waitForSmppIngressEvent", ApplicationLog.Status.ERROR,
                        MessageTrace.fields(ine == null ? null : ine.pMsg, field("reason", "interrupted")));
            }
        } while (currentBatchSize < maxBatchSize && remainingTime >= 0);

        if (!pendingEvents.isEmpty()) {
            ApplicationLog.write(logger.atDebug(), "processSmppIngressBatch", ApplicationLog.Status.SUCCESS,
                    field("size", pendingEvents.size()));
            worker.processIngressMessages(pendingEvents);
            pendingEvents = new ArrayList<>(maxBatchSize + 1);
        }

        if (!notifyFailure.isEmpty()) {
            notifyClientsForFailure(notifyFailure);
            notifyFailure = new ArrayList<>();
        }
    }

    public void processInEvent(InEvent<M> ine) {
        try {
            pendingEvents.add(ine);
        } catch (Exception ex) {
            ApplicationLog.write(logger.atError().setCause(ex), "prepareSmppIngressBatch", ApplicationLog.Status.ERROR);
            notifyFailure.add(ine);
        }
    }

    private void notifyClientsForFailure(Collection<InEvent<M>> data) {
        for (InEvent<M> out : data) {
            SubmitSmResp rsp = SmppServerUtil.createSubmitRsp(out.submitSm, SmppConstants.STATUS_SUBMITFAIL, null);
            worker.enqueueOut(rsp);
        }
    }

}
