package gr.cytech.sendium.core.smpp.client;

import com.cloudhopper.smpp.PduAsyncResponse;
import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.SmppSession;
import com.cloudhopper.smpp.pdu.DeliverSm;
import com.cloudhopper.smpp.pdu.GenericNack;
import com.cloudhopper.smpp.pdu.PartialPdu;
import com.cloudhopper.smpp.pdu.Pdu;
import com.cloudhopper.smpp.pdu.PduRequest;
import com.cloudhopper.smpp.pdu.PduResponse;
import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.pdu.SubmitSmResp;
import com.cloudhopper.smpp.type.RecoverablePduException;
import com.cloudhopper.smpp.type.UnrecoverablePduException;
import com.cloudhopper.smpp.util.SmppUtil;
import com.google.common.base.Strings;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.smpp.SmsgSmppSessionHandler;
import gr.cytech.sendium.core.smpp.util.SmppServerUtil;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.MessageTrace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.channels.ClosedChannelException;
import java.util.concurrent.CompletionStage;

import static gr.cytech.sendium.util.ApplicationLog.field;

public class SmppClientSessionHandler implements SmsgSmppSessionHandler {
    public SmppSession session;
    public long lastPduTimestamp;
    public long sessionStartTime;

    protected final SmppClientWorker.ConnectionInfo info;
    protected final SmppClientWorker smppClientWorker;
    protected final Logger logger;
    protected int consecutiveFailedEnquireLinks;

    public SmppClientSessionHandler(SmppClientWorker smppClientWorker, SmppClientWorker.ConnectionInfo info) {
        this.smppClientWorker = smppClientWorker;
        this.logger = LoggerFactory.getLogger(
                SmppClientSessionHandler.class.getCanonicalName() + "." + smppClientWorker.getFullName());
        this.consecutiveFailedEnquireLinks = 0;
        this.info = info;
        this.sessionStartTime = System.currentTimeMillis();
    }

    public SmppSession getSession() {
        return session;
    }

    public long getSessionStartTime() {
        return sessionStartTime;
    }

    public void setSession(SmppSession session) {
        this.session = session;
    }

    @Override
    public void configMaxRate(String accountId) {
        // WHY: This no-op keeps the client handler compatible with the server handler.
    }

    @Override
    public double getRate() {
        return smppClientWorker.getTransactionsPerSecond();
    }

    @Override
    public long getLastPduTimestamp() {
        return lastPduTimestamp;
    }

    @Override
    public boolean isBackupConnection() {
        return info.type() == SmppClientWorker.ConnectionType.BACKUP;
    }

    public SmppClientWorker.ConnectionInfo getConnectionInfo() {
        return info;
    }

    /**
     * Called when a request PDU such as a "DeliverSM" has been received on a
     * session.  This method provides a simply way to return a response PDU.
     * If a non-null response PDU is returned, this pdu will be sent
     * back on the session's channel.  If the response PDU is null, then no
     * response will be sent back and its up to the implementation to send
     * back the response instead.
     *
     * @param pduRequest The request PDU received on this session
     * @return The response PDU to send back OR null if no response should be returned.
     */
    public PduResponse firePduRequestReceived(PduRequest pduRequest) {
        pduRequest.setReferenceObject(this);
        PduResponse resp;
        switch (pduRequest.getCommandId()) {
            case SmppConstants.CMD_ID_DELIVER_SM:
                DeliverSm deliverSm = (DeliverSm) pduRequest;
                if (SmppUtil.isMessageTypeAnyDeliveryReceipt(deliverSm.getEsmClass())) {
                    if (smppClientWorker.isDlrProcessingAsynchronous()) {
                        long processingStart = System.currentTimeMillis();
                        SmppSession sourceSession = session;
                        CompletionStage<PduResponse> persisted = smppClientWorker.parseDlrAndCreateResponseAsync(deliverSm);
                        persisted.whenComplete((response, failure) -> sendDeferredDlrResponse(sourceSession, deliverSm, response, failure, processingStart));
                        return null;
                    }
                    resp = smppClientWorker.parseDlrAndCreateResponse(deliverSm);
                } else if (SmppUtil.isMessageTypeIntermediateDeliveryReceipt(deliverSm.getEsmClass())) {
                    resp = deliverSm.createResponse();
                    // WHY: Acknowledge the carrier PDU even when it cannot be routed to the DLR or MO parser.
                } else {
                    resp = smppClientWorker.parseMoAndCreateResponse(deliverSm);
                }
                resp.setReferenceObject(this);
                ApplicationLog.write(logger.atDebug(), "respondToSmppRequest", ApplicationLog.Status.SUCCESS,
                        MessageTrace.pduFields(pduRequest, logFields(responseStatus(resp))));
                break;
            case SmppConstants.CMD_ID_SUBMIT_SM:
                SubmitSm submitSm = (SubmitSm) pduRequest;
                resp = smppClientWorker.parseMoAndCreateResponse(submitSm);
                ApplicationLog.write(logger.atDebug(), "respondToSmppRequest", ApplicationLog.Status.SUCCESS,
                        MessageTrace.pduFields(pduRequest, logFields(responseStatus(resp))));
                break;
            case SmppConstants.CMD_ID_ENQUIRE_LINK:
                resp = pduRequest.createResponse();
                resp.setReferenceObject(this);
                if (logger.isTraceEnabled()) {
                    ApplicationLog.write(logger.atTrace(), "respondToSmppRequest", ApplicationLog.Status.SUCCESS,
                            MessageTrace.pduFields(pduRequest, logFields(responseStatus(resp))));
                }
                break;
            case SmppConstants.CMD_ID_UNBIND:
                resp = pduRequest.createResponse();
                resp.setReferenceObject(this);
                ApplicationLog.write(logger.atInfo(), "respondToSmppRequest", ApplicationLog.Status.SUCCESS,
                        MessageTrace.pduFields(pduRequest, logFields(responseStatus(resp))));
                break;
            default:
                ApplicationLog.write(logger.atDebug(), "receiveSmppRequest", ApplicationLog.Status.ERROR,
                        MessageTrace.pduFields(pduRequest, logFields(field("reason", "unsupportedCommand"))));
                resp = SmppServerUtil.createGenericNack(pduRequest, SmppConstants.STATUS_INVCMDID);
                break;
        }

        return resp;
    }

    private void sendDeferredDlrResponse(SmppSession sourceSession, DeliverSm request, PduResponse response,
                                         Throwable failure, long processingStart) {
        if (failure != null || response == null) {
            response = request.createResponse();
            response.setCommandStatus(SmppConstants.STATUS_SYSERR);
        }
        response.setReferenceObject(this);
        try {
            if (sourceSession != null) {
                sourceSession.sendResponsePdu(response, processingStart);
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            ApplicationLog.write(logger.atWarn().setCause(e), "acknowledgeProviderReceipt", ApplicationLog.Status.ERROR,
                    MessageTrace.pduFields(request, logFields()));
        }
    }

    /**
     * Called when a request PDU has not received an associated response within
     * the expiry time.  Usually, this means the request should be retried.
     *
     * @param pduRequest The request PDU received on this session
     */
    public void firePduRequestExpired(PduRequest pduRequest) {
        ApplicationLog.write(logger.atInfo(), "receiveExpiredRequestPdu", ApplicationLog.Status.SUCCESS,
                MessageTrace.pduFields(pduRequest, logFields()));

        switch (pduRequest.getCommandId()) {
            case SmppConstants.CMD_ID_SUBMIT_SM:
                if (pduRequest.getReferenceObject() != null) {
                    if (smppClientWorker.handleCoordinatedResponse(pduRequest.getReferenceObject(),
                            SmppConstants.STATUS_DELIVERYFAILURE, null, ProviderRequestMetrics.Result.TIMEOUT)) {
                        return;
                    }
                    StandardMessage msg = (StandardMessage) pduRequest.getReferenceObject();
                    smppClientWorker.handleResponse(this, SmppConstants.STATUS_DELIVERYFAILURE, null, msg);

                } else {
                    ApplicationLog.write(logger.atWarn(), "receiveExpiredRequestPdu", ApplicationLog.Status.ERROR,
                            MessageTrace.pduFields(pduRequest, logFields(field("reason", "missingReferenceObject"))));
                    return;
                }
                break;
            case SmppConstants.CMD_ID_ENQUIRE_LINK:
                handleFailedEnquireLink();
                break;
            default:
        }
    }

    /**
     * Called when the underlying channel of a session has been closed and it
     * wasn't at the request of our side.  This will either indicate the remote
     * system closed the socket OR the connection dropped in-between.  If the
     * session's actual "close" method was called, this won't be triggered.
     */
    public void fireChannelUnexpectedlyClosed() {
        ApplicationLog.write(logger.atWarn(), "smppChannel", ApplicationLog.Status.ERROR,
                logFields(field("reason", "closedUnexpectedly")));
        smppClientWorker.removeConnection(this, false, true);
    }

    /**
     * Called when a response PDU is received for a previously sent request PDU.
     * Only "expected" responses are passed to this method. An "expected" response
     * is a response that matches a previously sent request.  Both the original
     * request and the response along with other info is passed to this method.
     * <p/>
     * NOTE: If another thread is "waiting" for a response, that thread will
     * receive it vs. this method.  This method will only receive expected
     * responses that were either sent "asynchronously" or received after the
     * originating thread timed out while waiting for a response.
     *
     * @param pduAsyncResponse The "expected" response PDU received on this session
     */
    public void fireExpectedPduResponseReceived(PduAsyncResponse pduAsyncResponse) {
        if (logger.isTraceEnabled()) {
            ApplicationLog.write(logger.atTrace(), "receiveExpectedPduResponse", ApplicationLog.Status.SUCCESS,
                    MessageTrace.pduFields(pduAsyncResponse.getResponse(), logFields()));
        }

        // WHY: A peer may answer with a generic NACK rather than the response type expected for the request.
        switch (pduAsyncResponse.getRequest().getCommandId()) {
            case SmppConstants.CMD_ID_SUBMIT_SM:
                SubmitSm submit = (SubmitSm) pduAsyncResponse.getRequest();
                if (smppClientWorker.handleCoordinatedResponse(submit.getReferenceObject(),
                        pduAsyncResponse.getResponse().getCommandStatus(),
                        pduAsyncResponse.getResponse() instanceof SubmitSmResp response ? response.getMessageId() : null,
                        !(pduAsyncResponse.getResponse() instanceof SubmitSmResp) ? ProviderRequestMetrics.Result.PROTOCOL_ERROR :
                                pduAsyncResponse.getResponse().getCommandStatus() == SmppConstants.STATUS_OK ?
                                        ProviderRequestMetrics.Result.ACCEPTED : ProviderRequestMetrics.Result.REJECTED)) {
                    return;
                }
                SubmitSmResp resp = (SubmitSmResp) pduAsyncResponse.getResponse();
                int statusCode = resp.getCommandStatus();
                StandardMessage msg = (StandardMessage) submit.getReferenceObject();
                String respMessageId = resp.getMessageId();
                if (msg == null) {
                    ApplicationLog.write(logger.atWarn(), "receiveExpectedPduResponse", ApplicationLog.Status.ERROR,
                            MessageTrace.pduFields(submit, logFields(field("reason", "missingAttachedMessage"),
                                    responseStatus(resp))));
                    return;
                }
                smppClientWorker.handleResponse(this, statusCode, respMessageId, msg);
                break;
            case SmppConstants.CMD_ID_ENQUIRE_LINK:
                if (pduAsyncResponse.getRequest().getCommandStatus() == SmppConstants.STATUS_OK) {
                    handleSuccessEnquireLink();
                } else if (pduAsyncResponse.getRequest().getCommandStatus() != SmppConstants.STATUS_OK) {
                    handleFailedEnquireLink();
                }
                break;
            case SmppConstants.CMD_ID_BIND_TRANSCEIVER:
            case SmppConstants.CMD_ID_BIND_RECEIVER:
            case SmppConstants.CMD_ID_BIND_TRANSMITTER:
            default:
                break;
        }
    }

    /**
     * Called when a response PDU is received for a request this session never sent.
     * Only "unexpected" responses are passed to this method. An "unexpected" response
     * is a response that does NOT match a previously sent request.  That can
     * either happen because it really is an invalid response OR another thread
     * that originated the request "cancelled" it.  Cancelling is VERY uncommon
     * so an invalid response is more likely.
     *
     * @param pduResponse The "unexpected" response PDU received on this session
     */
    public void fireUnexpectedPduResponseReceived(PduResponse pduResponse) {
        ApplicationLog.write(logger.atWarn(), "receiveUnexpectedPduResponse", ApplicationLog.Status.ERROR,
                MessageTrace.pduFields(pduResponse, logFields(field("action", "ignored"))));
    }

    /**
     * Called when an "unrecoverable" exception has been thrown downstream in
     * the session's pipeline.  The best example is a PDU that has an impossible
     * sequence number.  The recommended action is almost always to close the
     * session and attempt to rebind at a later time.
     *
     * @param e The exception
     */
    public void fireUnrecoverablePduException(UnrecoverablePduException e) {
        ApplicationLog.write(logger.atWarn(), "destroySmppSession", ApplicationLog.Status.SUCCESS,
                logFields(field("reason", "unrecoverablePduException"), field("exception", e)));
        smppClientWorker.removeConnection(this, true, true);
    }

    /**
     * Called when a "recoverable" exception has been thrown downstream in
     * the session's pipeline.  The best example is a PDU that may have been
     * missing some fields such as NULL byte.  A "recoverable" exception always
     * includes a "PartialPdu" which always contains enough information to
     * create a "NACK" back.  That's the recommended behavior of implementations --
     * to trigger a GenericNack for PduRequests.
     */
    public void fireRecoverablePduException(RecoverablePduException e) {
        ApplicationLog.write(logger.atWarn(), "receiveRecoverablePduException", ApplicationLog.Status.ERROR,
                logFields(field("exception", e)));

        PartialPdu partialPdu = (PartialPdu) e.getPartialPdu();
        if (smppClientWorker.handleCoordinatedResponse(partialPdu.getReferenceObject(),
                partialPdu.getCommandStatus() == SmppConstants.STATUS_OK ? SmppConstants.STATUS_UNKNOWNERR :
                        partialPdu.getCommandStatus(), null, ProviderRequestMetrics.Result.PROTOCOL_ERROR)) {
            return;
        }
        if (partialPdu.getReferenceObject() != null && partialPdu.getReferenceObject() instanceof StandardMessage) {
            StandardMessage msg = (StandardMessage) partialPdu.getReferenceObject();
            int commandStatus = partialPdu.getCommandStatus();
            if (commandStatus == SmppConstants.STATUS_OK) {
                commandStatus = SmppConstants.STATUS_UNKNOWNERR;
            }
            smppClientWorker.handleResponse(this, commandStatus, null, msg);
            return;
        }

        if (partialPdu.isRequest()) {
            partialPdu.setReferenceObject(this);
            GenericNack resp = partialPdu.createResponse();
            try {
                this.session.sendResponsePdu(resp);
            } catch (Exception ex) {
                ApplicationLog.write(logger.atWarn().setCause(ex), "sendPartialPduGenericNack", ApplicationLog.Status.ERROR,
                        logFields());
            }
        }
    }

    /**
     * Called when any exception/throwable has been thrown downstream in
     * the session's pipeline that wasn't of the types: UnrecoverablePduException
     * or RecoverablePduException.
     */
    public void fireUnknownThrowable(Throwable t) {
        if (t != null) {
            if (t instanceof ClosedChannelException) {
                fireChannelUnexpectedlyClosed();
            } else {
                ApplicationLog.write(logger.atWarn(), "receiveUnknownThrowable", ApplicationLog.Status.ERROR,
                        logFields(field("exception", t)));
            }
        }
    }

    /**
     * Lookup a "command_status" value and returns a String that represents a result
     * message (description) of what the value means.  A way to add helpful
     * debugging information into log files or management interfaces.  This value
     * is printed out via the toString() method for a PDU response.
     *
     * @param commandStatus The command_status field to lookup
     * @return A String representing a short description of what the command_status value represents.  For example, a command_status of 0 usually means "OK"
     */
    public String lookupResultMessage(int commandStatus) {
        String resp = SmppConstants.STATUS_MESSAGE_MAP.get(commandStatus);
        if (Strings.isNullOrEmpty(resp)) {
            resp = "UNKNOWN ERROR";
        }
        return resp;
    }

    /**
     * Lookup a name for the tag of a TLV and returns a String that represents a
     * name for it.  A way to add helpful debugging information into logfiles or
     * management interfaces.
     *
     * @param tag The TLV's tag value to lookup
     * @return A String representing a short name of what the tag value represents.  For example, a tag of 0x001E usually means "receipted_message_id"
     */
    public String lookupTlvTagName(short tag) {
        return SmppConstants.TAG_NAME_MAP.get(tag);
    }

    /**
     * Called when ANY PDU received from connection.
     * This method could be used to sniff all incoming SMPP packet traffic,
     * and also permit/deny it from further processing.
     * Could be used for advanced packet logging, counters and filtering.
     *
     * @param pdu the pdu
     * @return boolean allow PDU processing. If false PDU would be discarded.
     */
    public boolean firePduReceived(Pdu pdu) {
        lastPduTimestamp = System.currentTimeMillis();

        pdu.setReferenceObject(this);
        if (logger.isTraceEnabled()) {
            ApplicationLog.write(logger.atTrace(), "receivePdu", ApplicationLog.Status.SUCCESS,
                    MessageTrace.pduFields(pdu, logFields()));
        }
        return true;
    }

    /**
     * Called when ANY PDU dispatched from connection.
     * This method could be used to sniff all outgoing SMPP packet traffic,
     * and also permit/deny it from sending.
     * Could be used for advanced packet logging, counters and filtering.
     *
     * @param pdu the pdu
     * @return boolean allow PDU sending. If false PDU would be discarded.
     */
    public boolean firePduDispatch(Pdu pdu) {
        if (logger.isTraceEnabled()) {
            ApplicationLog.write(logger.atTrace(), "dispatchPdu", ApplicationLog.Status.SUCCESS,
                    MessageTrace.pduFields(pdu, logFields()));
        }
        return true;
    }

    public boolean isSessionBound() {
        return session != null && session.isBound();
    }

    public void handleSuccessEnquireLink() {
        this.consecutiveFailedEnquireLinks = 0;
    }

    public void handleFailedEnquireLink() {
        this.consecutiveFailedEnquireLinks++;
        int maxErrors = smppClientWorker.getMaxConsecutiveFailedEnquireLinksBeforeReconnecting();
        if (maxErrors > 0 && this.consecutiveFailedEnquireLinks >= maxErrors) {
            ApplicationLog.write(logger.atWarn(), "removeSmppConnection", ApplicationLog.Status.SUCCESS,
                    logFields(field("reason", "maxConsecutiveFailedEnquireLinks"), field("maxErrors", maxErrors)));
            smppClientWorker.removeConnection(this, true, true);
        }
    }

    private ApplicationLog.Field[] logFields(ApplicationLog.Field... eventFields) {
        var fields = new ApplicationLog.Field[eventFields.length + 3];
        fields[0] = field("worker", smppClientWorker.getFullName());
        fields[1] = field("bindType", session == null ? null : session.getBindType());
        fields[2] = field("sessionState", session == null ? null : session.getStateName());
        System.arraycopy(eventFields, 0, fields, 3, eventFields.length);
        return fields;
    }

    private static ApplicationLog.Field responseStatus(PduResponse response) {
        return field("responseStatus", response == null ? null : response.getCommandStatus());
    }

    @Override
    public String toString() {
        return smppClientWorker.getFullName() + ".SessionHandler{" +
                (session == null ?
                        "session=<NO SESSION>" :
                        "session.bindType=" + session.getBindType() +
                                ", session.status=" + session.getStateName()) +
                '}';
    }
}
