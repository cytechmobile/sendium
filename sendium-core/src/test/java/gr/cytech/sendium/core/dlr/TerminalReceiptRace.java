package gr.cytech.sendium.core.dlr;

import gr.cytech.sendium.core.dlr.ProviderDlrEvent.Receipt;
import gr.cytech.sendium.core.message.StandardMessage;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

final class TerminalReceiptRace {
    private TerminalReceiptRace() {
    }

    static void assertSingleWinner(DlrStorage storage, MessageState message, String provider) throws Exception {
        String gatewayId = message.getGatewayMsgId();
        var delivered = new Receipt(provider, "one", MessageState.MessageStatus.DELIVERED,
                StandardMessage.DLR_STAT_DELIVRD, "0");
        var failed = new Receipt(provider, "two", MessageState.MessageStatus.FAILED,
                StandardMessage.DLR_STAT_FAILED, "1");
        storage.recordProviderAccepted(message, provider, delivered.providerMessageId());
        storage.recordProviderAccepted(message, provider, failed.providerMessageId());

        var start = new CyclicBarrier(2);
        var executor = Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory());
        try {
            var results = executor.invokeAll(List.of(
                    resolve(storage, delivered, start), resolve(storage, failed, start)), 10, TimeUnit.SECONDS);
            assertThat(results.getFirst().isCancelled()).as("delivered receipt timed out").isFalse();
            assertThat(results.getLast().isCancelled()).as("failed receipt timed out").isFalse();
            var first = results.getFirst().get();
            var second = results.getLast().get();
            assertThat(first.isPresent()).as("exactly one terminal receipt wins").isNotEqualTo(second.isPresent());

            var expected = first.isPresent() ? delivered : failed;
            assertReceipt(first.orElseGet(second::orElseThrow), gatewayId, expected);
            assertReceipt(storage.getState(gatewayId).orElseThrow(), gatewayId, expected);
        } finally {
            executor.shutdownNow();
        }
    }

    private static Callable<Optional<MessageState>> resolve(DlrStorage storage, Receipt receipt, CyclicBarrier start) {
        return () -> {
            start.await(5, TimeUnit.SECONDS);
            return storage.resolveDlr(receipt.providerName(), receipt.providerMessageId(), receipt.status(),
                    receipt.dlrState(), receipt.errorCode());
        };
    }

    private static void assertReceipt(MessageState actual, String gatewayId, Receipt expected) {
        assertThat(actual.getGatewayMsgId()).isEqualTo(gatewayId);
        assertThat(actual.getProviderName()).isEqualTo(expected.providerName());
        assertThat(actual.getProviderMessageId()).isEqualTo(expected.providerMessageId());
        assertThat(actual.getStatus()).isEqualTo(expected.status());
        assertThat(actual.getDlrState()).isEqualTo(expected.dlrState());
        assertThat(actual.getErrorCode()).isEqualTo(expected.errorCode());
    }
}
