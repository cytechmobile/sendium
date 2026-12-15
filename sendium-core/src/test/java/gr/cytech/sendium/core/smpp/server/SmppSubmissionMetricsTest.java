package gr.cytech.sendium.core.smpp.server;

import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.SmppSession;
import com.cloudhopper.smpp.SmppSessionConfiguration;
import com.cloudhopper.smpp.pdu.DeliverSm;
import com.cloudhopper.smpp.pdu.EnquireLink;
import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.type.SmppProcessingException;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.auth.CredentialFileWatcher;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.external.filter.FilterException;
import gr.cytech.sendium.external.filter.FilterStatusCodes;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SmppSubmissionMetricsTest {
    @Test
    void acceptedResponsesUseAuthenticatedAccountAcrossSessionsAndWorkers() {
        var other = new MetricsWorker();
        try {
            other.bindSubmissionMetrics(metrics);
            for (var target : List.of(worker, other)) {
                var context = mock(SmppSessionContext.class);
                when(context.getAccountId()).thenReturn("shared-account");
                var session = mock(SmppSession.class);
                when(session.getConfiguration()).thenReturn(new SmppSessionConfiguration());
                var handler = new SmppServerSessionHandler<>(target, 1L, session, context, mock(SubmitSmProcessor.class));
                var response = new SubmitSm().createResponse();
                response.setReferenceObject(new Object[]{handler, System.currentTimeMillis()});
                target.enqueueOut(response);
                var rejected = new SubmitSm().createResponse();
                rejected.setCommandStatus(SmppConstants.STATUS_SUBMITFAIL);
                rejected.setReferenceObject(response.getReferenceObject());
                target.enqueueOut(rejected);
            }
            assertThat(metrics.get("sendium.sms.account.submissions").tags("accountId", "shared-account", "ingress", "smpp")
                    .counter().count()).isEqualTo(2);
            assertThat(count("accepted")).isEqualTo(2);
            assertThat(count("rejected")).isEqualTo(2);
        } finally {
            other.messagePartsHandler.stop();
        }
    }

    @Test
    void configuredAccountIsUsedWithoutInventingOneFromLegacySystemId() {
        for (String account : new String[]{"configured-account", null}) {
            var credential = new CredentialFileWatcher.Credential(CredentialFileWatcher.CredentialType.SMPP,
                    account, null, "legacy-system", "secret", null, null);
            var context = new BasicSmppSessionContext(mock(SmppServerWorker.class), credential);
            var session = mock(SmppSession.class);
            when(session.getConfiguration()).thenReturn(new SmppSessionConfiguration());
            var handler = new SmppServerSessionHandler<>(worker, 1L, session, context, mock(SubmitSmProcessor.class));
            var response = new SubmitSm().createResponse();
            response.setReferenceObject(new Object[]{handler, System.currentTimeMillis()});
            worker.enqueueOut(response);
        }
        assertThat(metrics.get("sendium.sms.account.submissions").tag("accountId", "configured-account").counter().count()).isEqualTo(1);
        assertThat(metrics.find("sendium.sms.account.submissions").tag("accountId", "legacy-system").counter()).isNull();
        assertThat(count("accepted")).isEqualTo(2);
    }

    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final MetricsWorker worker = new MetricsWorker();

    SmppSubmissionMetricsTest() {
        worker.bindSubmissionMetrics(metrics);
    }

    @AfterEach
    void close() {
        worker.messagePartsHandler.stop();
        metrics.close();
    }

    @Test
    void countsAcceptedAndCapacityRejectedSubmissionsWithoutCountingCleanup() throws Exception {
        var accepted = new Queue<>(new ArrayBlockingQueue<StandardMessage>(1));
        worker.setAcceptedQueue(accepted);
        worker.enqueueIn(event(null));
        worker.enqueueIn(event(null));
        assertThat(count("accepted")).isEqualTo(1);
        assertThat(count("rejected")).isEqualTo(1);
        assertThat(metrics.get("sendium.sms.account.submissions").tag("accountId", "account").counter().count()).isEqualTo(1);
        assertThat(accepted.poll()).isNotNull();
        assertThat(count("accepted")).isEqualTo(1);
        assertThat(count("rejected")).isEqualTo(1);
    }

    @Test
    void duplicateMultipartAdmissionsCountButAssemblyDoesNot() {
        worker.enqueueIn(event("0500037F0201"));
        worker.enqueueIn(event("0500037F0201"));
        worker.enqueueIn(event("0500037F0202"));
        assertThat(count("accepted")).isEqualTo(3);
        var events = List.copyOf(worker.getInEventQueue());
        worker.getInEventQueue().clear();
        worker.handleIngressMessages(events);
        worker.handleIngressMessages(List.of(worker.getInEventQueue().remove()));
        assertThat(count("accepted")).isEqualTo(3);
        assertThat(count("rejected")).isZero();
        assertThat(metrics.get("sendium.sms.account.submissions").tag("accountId", "account").counter().count()).isEqualTo(3);
    }

    @Test
    void countsParsingProcessorAndStoppingRejections() throws Exception {
        var processor = mock(SubmitSmProcessor.class);
        var handler = handler(processor);
        handler.handleSubmitSm(new SubmitSm());
        var invalidSchedule = new SubmitSm();
        invalidSchedule.setScheduleDeliveryTime("invalid");
        handler.handleSubmitSm(invalidSchedule);
        var valid = new SubmitSm();
        valid.setShortMessage(new byte[]{65});
        when(processor.processSubmitSm(any(), any(), any(), any()))
                .thenThrow(new SmppProcessingException(SmppConstants.STATUS_SUBMITFAIL));
        handler.handleSubmitSm(valid);
        worker.stopAcceptingSubmitSm();
        handler.handleSubmitSm(new SubmitSm());
        assertThat(count("accepted")).isZero();
        assertThat(count("rejected")).isEqualTo(4);
    }

    @Test
    void countsBeforeInsertFilterDropWithoutAdmission() throws Exception {
        var accepted = new Queue<StandardMessage>();
        worker.setAcceptedQueue(accepted);
        var filter = mock(AbstractOutWorker.class);
        doThrow(new FilterException(filter, FilterStatusCodes.DROP, null, "blocked"))
                .when(filter).doFilter(any(), any());
        worker.setBeforeInsertMessageFilters(List.of(filter));
        worker.enqueueIn(event(null));
        assertThat(count("accepted")).isZero();
        assertThat(count("rejected")).isEqualTo(1);
        assertThat(accepted.isEmpty()).isTrue();
    }

    @Test
    void bindingIsOptionalForProgrammaticallyConstructedWorkers() {
        var unbound = new MetricsWorker();
        try {
            unbound.enqueueOut(new SubmitSm().createResponse());
            assertThat(count("accepted")).isZero();
            assertThat(count("rejected")).isZero();
        } finally {
            unbound.messagePartsHandler.stop();
        }
    }

    @Test
    void workersShareTheSameBoundedSmppSeries() {
        var other = new MetricsWorker();
        try {
            other.bindSubmissionMetrics(metrics);
            worker.enqueueOut(new SubmitSm().createResponse());
            other.enqueueOut(new SubmitSm().createResponse());
            assertThat(count("accepted")).isEqualTo(2);
            assertThat(metrics.getMeters()).hasSize(2);
        } finally {
            other.messagePartsHandler.stop();
        }
    }

    @Test
    void excludesHousekeepingDeliveryTrafficAndUnqueuedResponses() {
        var handler = handler(mock(SubmitSmProcessor.class));
        handler.firePduRequestReceived(new EnquireLink());
        worker.enqueueOut(new DeliverSm());
        worker.enqueueOut(new DeliverSm().createResponse());
        assertThat(count("accepted")).isZero();
        assertThat(count("rejected")).isZero();
        doThrow(new RejectedExecutionException("stopped")).when(worker.outExecutor).execute(any());
        assertThatThrownBy(() -> worker.enqueueOut(new SubmitSm().createResponse()))
                .isInstanceOf(RejectedExecutionException.class);
        assertThat(count("accepted")).isZero();
    }

    private double count(String result) {
        return metrics.get("sendium.sms.submissions").tag("ingress", "smpp").tag("result", result).counter().count();
    }

    private SmppServerSessionHandler<StandardMessage> handler(SubmitSmProcessor<StandardMessage> processor) {
        var session = mock(SmppSession.class);
        var configuration = new SmppSessionConfiguration();
        configuration.setName("account");
        when(session.getConfiguration()).thenReturn(configuration);
        var context = mock(SmppSessionContext.class);
        when(context.getAccountId()).thenReturn("account");
        return new SmppServerSessionHandler<>(worker, 1L, session, context, processor);
    }

    private InEvent<StandardMessage> event(String udh) {
        var message = new StandardMessage();
        message.owner_id = "account";
        message.systemId = "system";
        message.from = "sender";
        message.to = "recipient";
        message.body = "part";
        message.binheader = udh;
        var request = new SubmitSm();
        request.setReferenceObject(new Object[]{handler(mock(SubmitSmProcessor.class)), System.currentTimeMillis()});
        return new InEvent<>(message, request, 1, new Timestamp(System.currentTimeMillis()));
    }

    private static final class MetricsWorker extends SmppServerWorker<StandardMessage> {
        private MetricsWorker() {
            super(new SmppServerWorkerReassemblyTest.TestConfigurationProvider(), "metrics", new Queue<>());
            keepOnRunning = true;
            outExecutor = mock(ThreadPoolExecutor.class);
        }
    }
}
