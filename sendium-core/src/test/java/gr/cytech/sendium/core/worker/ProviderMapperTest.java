package gr.cytech.sendium.core.worker;

import com.cloudhopper.smpp.SmppConstants;
import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.smpp.client.SmppClientWorker;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Key;
import gr.cytech.sendium.routing.RoutingFileParser;
import gr.cytech.sendium.routing.StandardOutboundDispatch;
import gr.cytech.sendium.routing.StandardRoutingManager;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class ProviderMapperTest {
    @Test
    void mapsSuccessfulSubmitResultViaAcceptedAndRouter() throws Exception {
        var correlations = new MemoryProviderCorrelationMap();
        var mapper = spy(new ProviderMapper(correlations));
        doReturn("providermapper.mapper").when(mapper).getFullName();
        doReturn("mapper").when(mapper).getInstanceName();
        doReturn(true).when(mapper).acceptsMessages();
        var mapperQueue = new Queue<StandardMessage>();
        when(mapper.offer(any())).thenAnswer(call -> mapperQueue.offer(call.getArgument(0)));
        var routing = new StandardRoutingManager() {
            {
                var rules = RoutingFileParser.parseRoutingTable(
                        List.of("mapper:type:==:" + StandardMessage.MSG_PROVIDER_SUBMIT_RESULT));
                parseNewRoutingTable(rules, List.of(mapper));
            }
        };
        var accepted = new Queue<StandardMessage>();
        var provider = new TestSmppProvider();
        provider.setAcceptedQueue(accepted);
        var original = submission("alpha-account");
        var key = new Key("alpha", "42");

        provider.acceptSubmit(original, key.providerMessageId()).toCompletableFuture().join();

        assertThat(correlations.find(key)).isEmpty();
        var metrics = new SimpleMeterRegistry();
        try {
            assertThat(StandardOutboundDispatch.dispatchAccepted(accepted, routing, metrics.counter("rejected"))).isTrue();
        } finally {
            metrics.close();
        }
        var result = mapperQueue.poll();
        assertThat(result).isInstanceOf(ProviderSubmitResult.class).isNotSameAs(original);
        assertThat(result.body).isNullOrEmpty();
        mapper.doMessage(0, result);
        assertThat(accepted.poll()).isNull();
        assertThat(correlations.find(key)).hasValueSatisfying(correlation -> {
            assertThat(correlation.sourceId()).isEqualTo(original.serial);
            assertThat(correlation.returnMetadata()).isEqualTo(original.dlrReturnMetadata);
        });
    }

    @Test
    void keepsSameProviderMessageIdSeparateAcrossProviders() {
        var correlations = new MemoryProviderCorrelationMap();
        var mapper = new ProviderMapper(correlations);
        var alpha = submission("alpha-account");
        var beta = submission("beta-account");
        var alphaKey = new Key("alpha", "42");
        var betaKey = new Key("beta", "42");
        Instant acceptedAt = Instant.parse("2026-12-10T12:00:00Z");
        mapper.doMessage(0, new ProviderSubmitResult(alpha, alphaKey, acceptedAt));
        mapper.doMessage(0, new ProviderSubmitResult(beta, betaKey, acceptedAt));

        assertThat(correlations.find(alphaKey))
                .contains(new ProviderCorrelationMap.Correlation(alpha.serial, alpha.dlrReturnMetadata, acceptedAt));
        assertThat(correlations.find(betaKey))
                .contains(new ProviderCorrelationMap.Correlation(beta.serial, beta.dlrReturnMetadata, acceptedAt));
    }

    private static StandardMessage submission(String accountId) {
        var part = new StandardMessage();
        part.serial = UUID.randomUUID().toString();
        part.body = "SMS body";
        part.from = "Sender";
        part.to = "306900000001";
        part.dlrReturnMetadata = DlrReturnMetadata.smpp(accountId, "client", part.from, part.to);
        return part;
    }

    private static final class TestSmppProvider extends SmppClientWorker<StandardMessage> {
        @Override
        public String decodeMessageID(boolean dlr, String messageId) {
            return messageId;
        }

        @Override
        public String getDlrProviderName() {
            return "alpha";
        }

        @Override
        public String getHashedMessageID(String messageId) {
            return "alpha-" + messageId;
        }

        @Override
        public void onMessageSuccess(StandardMessage message) {
        }

        CompletionStage<Void> acceptSubmit(StandardMessage message, String providerId) {
            return coordinatedProviderHandoff(message, SmppConstants.STATUS_OK, providerId);
        }
    }
}
