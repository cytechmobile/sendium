package gr.cytech.sendium.core.storage.postgresql;

import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.pdu.Pdu;
import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.pdu.SubmitSmResp;
import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.smpp.server.InEvent;
import gr.cytech.sendium.core.smpp.server.SmppServerWorker;
import gr.cytech.sendium.core.storage.memory.MemoryRoutedWorkStore;
import gr.cytech.sendium.core.storage.memory.MemorySelectedRouterStore;
import gr.cytech.sendium.core.storage.pending.PendingMessageData;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresqlPendingIngressIT extends PostgresqlStorageITSupport {
    @Test
    void smppCommitFailureDoesNotAcknowledge() throws Exception {
        var configuration = new SendiumConfigurationHandler();
        configuration.init();
        var legacy = new Queue<StandardMessage>();
        try (var pending = new PostgresqlPendingMessageStore(dataSource, 3);
             var coordinator = new DefaultOutboundCoordinator<>(pending, new MemorySelectedRouterStore<>(pending, 3),
                     new MemoryRoutedWorkStore<StandardMessage>(3, message -> PendingMessageData.capture(message).restore()));
             var worker = new IngressWorker(configuration, legacy)) {
            coordinator.start();
            worker.setIngressCoordinator(coordinator);
            worker.enqueueIn(event("committed"));
            assertThat(worker.responses).singleElement().satisfies(response -> {
                assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
                assertThat(((SubmitSmResp) response).getMessageId()).isNotBlank();
            });
            assertThat(count("message_source")).isOne();
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                        CREATE FUNCTION sendium.reject_commit() RETURNS trigger LANGUAGE plpgsql AS
                        $$ BEGIN RAISE EXCEPTION 'injected commit failure'; END $$;
                        CREATE CONSTRAINT TRIGGER reject_commit AFTER INSERT ON sendium.message_source
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION sendium.reject_commit()
                        """);
            }
            worker.enqueueIn(event("must not acknowledge"));
            assertThat(worker.responses).hasSize(2);
            assertThat(worker.responses.getLast().getCommandStatus()).isEqualTo(SmppConstants.STATUS_SYSERR);
            assertThat(((SubmitSmResp) worker.responses.getLast()).getMessageId()).isNullOrEmpty();
            assertThat(count("message_source")).isOne();
            assertThat(worker.getInEventQueue()).isEmpty();
            assertThat(legacy.isEmpty()).isTrue();
            assertThat(coordinator.isReady()).isFalse();
        }
    }

    private static InEvent<StandardMessage> event(String body) {
        var message = new StandardMessage();
        message.body = body;
        message.from = "sender";
        message.to = "306900000001";
        return new InEvent<>(message, new SubmitSm(), 1, new Timestamp(System.currentTimeMillis()));
    }

    private static final class IngressWorker extends SmppServerWorker<StandardMessage> implements AutoCloseable {
        private final List<Pdu> responses = new ArrayList<>();

        private IngressWorker(SendiumConfigurationHandler configuration, Queue<StandardMessage> legacy) {
            super(configuration, "postgresql-ingress", legacy);
            keepOnRunning = true;
        }

        @Override
        public void enqueueOut(Pdu response) {
            responses.add(response);
        }

        @Override
        public void close() {
            messagePartsHandler.stop();
        }
    }
}
