package gr.cytech.sendium.core.smpp.server.tasks;

import com.cloudhopper.smpp.pdu.Pdu;
import com.cloudhopper.smpp.pdu.PduRequest;
import com.cloudhopper.smpp.pdu.PduResponse;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.smpp.server.DlrDeliverSmReference;
import gr.cytech.sendium.core.smpp.server.SmppServerSessionHandler;
import gr.cytech.sendium.core.smpp.server.SmppServerWorker;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.MessageTrace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static gr.cytech.sendium.util.ApplicationLog.field;

public class OutTask<M extends StandardMessage> implements Runnable {
    private static final Logger logger = LoggerFactory.getLogger(OutTask.class);
    private final SmppServerWorker<M> worker;
    private final Pdu pdu;
    private M msg;
    private String deliverMsgId;

    public OutTask(SmppServerWorker<M> worker, Pdu pdu) {
        this.worker = worker;
        this.pdu = pdu;
    }

    @Override
    public void run() {
        boolean success;
        DlrDeliverSmReference<?> dlrReference =
                pdu.getReferenceObject() instanceof DlrDeliverSmReference<?> reference ? reference : null;
        StandardMessage durableDlr = dlrReference == null ? null : dlrReference.batch().getMessage();
        if (dlrReference != null && !dlrReference.batch().isActive()) {
            return;
        }
        try {
            if (pdu.isResponse()) {
                msg = null;
                Object ref = pdu.getReferenceObject();
                SmppServerSessionHandler handler;
                if (ref instanceof Object[]) {
                    Object[] arr = (Object[]) pdu.getReferenceObject();
                    handler = (SmppServerSessionHandler) arr[0];
                } else {
                    handler = (SmppServerSessionHandler) ref;
                }
                success = handler.sendPduResponse((PduResponse) pdu);
            } else {
                if (dlrReference != null) {
                    msg = null;
                    deliverMsgId = dlrReference.receiptMessageId();
                    if (!dlrReference.batch().beginSend()) {
                        return;
                    }
                    success = dlrReference.handler().sendPduRequest((PduRequest) pdu);
                } else {
                    Object[] arr = (Object[]) pdu.getReferenceObject();
                    SmppServerSessionHandler handler = (SmppServerSessionHandler) arr[0];
                    msg = (M) arr[1];
                    deliverMsgId = arr.length > 2 && arr[2] instanceof String id ? id : null;
                    success = handler.sendPduRequest((PduRequest) pdu);
                }
            }
        } catch (Exception e) {
            success = false;
            ApplicationLog.write(logger.atWarn().setCause(e), "sendSmppPdu", ApplicationLog.Status.ERROR,
                    field("worker", worker.getFullName()));
        }

        if (!success) {
            if (dlrReference != null) {
                if (MessageTrace.shouldLog(worker.getConfigurationProvider(), MessageTrace.EVENT_DELIVER_FAILED)) {
                    ApplicationLog.write(logger.atWarn(), "deliverToClient", ApplicationLog.Status.ERROR,
                            MessageTrace.fields(durableDlr, field("worker", worker.getFullName())));
                }
                dlrReference.batch().fail("send_failed");
            } else {
                worker.outTaskFailed(pdu, msg);
            }
        } else if (!pdu.isResponse() && (msg != null || durableDlr != null)) {
            if (MessageTrace.shouldLog(worker.getConfigurationProvider(), MessageTrace.EVENT_DELIVER_SENT)) {
                ApplicationLog.write(logger.atInfo(), "deliverToClient", MessageTrace.Status.SENT,
                        MessageTrace.fields(msg != null ? msg : durableDlr, field("worker", worker.getFullName()),
                                field("deliverMsgId", deliverMsgId)));
            }
        }
    }

    public Pdu getPdu() {
        return pdu;
    }
}
