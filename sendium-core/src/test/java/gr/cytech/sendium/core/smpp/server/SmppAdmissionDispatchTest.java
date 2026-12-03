package gr.cytech.sendium.core.smpp.server;

import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.pdu.Pdu;
import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.pdu.SubmitSmResp;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundCoordinator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@Timeout(15)
class SmppAdmissionDispatchTest {
    @Test
    void rejectsOverflowWithoutRunningAdmission() throws Exception {
        var worker = new TestWorker();
        var release = new CountDownLatch(1);
        var running = new CountDownLatch(100);
        try {
            for (int index = 0; index < 100; index++) {
                worker.dispatchSubmitSm(new SubmitSm(), () -> {
                    running.countDown();
                    await(release);
                });
            }
            assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
            for (int index = 0; index < 1_000; index++) {
                worker.dispatchSubmitSm(new SubmitSm(), () -> { });
            }
            var admitted = new AtomicBoolean();
            var rejected = new SubmitSm();
            rejected.setSequenceNumber(1101);
            worker.dispatchSubmitSm(rejected, () -> admitted.set(true));
            assertThat(admitted).isFalse();
            assertThat(worker.responses).singleElement().satisfies(response -> {
                assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_THROTTLED);
                assertThat(response.getSequenceNumber()).isEqualTo(1101);
                assertThat(response.getMessageId()).isNullOrEmpty();
            });
        } finally {
            release.countDown();
            worker.stopAcceptingSubmitSm();
            worker.awaitSubmissionProcessing();
        }
    }

    @Test
    void shutdownWaitsWithoutInterruptingActiveAdmission() throws Exception {
        var worker = new TestWorker();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                worker.dispatchSubmitSm(new SubmitSm(), () -> {
                    if (worker.beginSubmitSm()) {
                        try {
                            entered.countDown();
                            await(release);
                            interrupted.set(Thread.currentThread().isInterrupted());
                        } finally {
                            worker.endSubmitSm();
                        }
                    }
                });
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var stopping = new CountDownLatch(1);
                var stopped = callers.submit(() -> {
                    stopping.countDown();
                    worker.stopAcceptingSubmitSm();
                    worker.awaitSubmissionProcessing();
                });
                assertThat(stopping.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(stopped.isDone()).isFalse();
                release.countDown();
                stopped.get(5, TimeUnit.SECONDS);
                assertThat(interrupted).isFalse();
                var invoked = new AtomicBoolean();
                worker.dispatchSubmitSm(new SubmitSm(), () -> invoked.set(true));
                assertThat(invoked).isFalse();
                assertThat(worker.responses).singleElement()
                        .extracting(SubmitSmResp::getCommandStatus).isEqualTo(SmppConstants.STATUS_SYSERR);
            } finally {
                release.countDown();
                worker.stopAcceptingSubmitSm();
                worker.awaitSubmissionProcessing();
            }
        }
    }

    @Test
    void interruptedShutdownDoesNotInterruptActiveAdmission() throws Exception {
        var worker = new TestWorker();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var admissionInterrupted = new AtomicBoolean();
        var shutdownInterruptRestored = new AtomicBoolean();
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                worker.dispatchSubmitSm(new SubmitSm(), () -> {
                    entered.countDown();
                    try {
                        await(release);
                    } finally {
                        admissionInterrupted.set(Thread.currentThread().isInterrupted());
                    }
                });
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var joining = new CountDownLatch(1);
                var stopped = callers.submit(() -> {
                    worker.stopAcceptingSubmitSm();
                    Thread.currentThread().interrupt();
                    joining.countDown();
                    worker.awaitSubmissionProcessing();
                    shutdownInterruptRestored.set(Thread.currentThread().isInterrupted());
                });
                assertThat(joining.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(stopped.isDone()).isFalse();
                release.countDown();
                stopped.get(5, TimeUnit.SECONDS);
                assertThat(admissionInterrupted).isFalse();
                assertThat(shutdownInterruptRestored).isTrue();
            } finally {
                release.countDown();
                worker.stopAcceptingSubmitSm();
                worker.awaitSubmissionProcessing();
            }
        }
    }

    @Test
    void queuedSubmissionIsRejectedWhenShutdownFencesProcessing() throws Exception {
        var worker = new TestWorker();
        var release = new CountDownLatch(1);
        var running = new CountDownLatch(100);
        try {
            for (int index = 0; index < 100; index++) {
                worker.dispatchSubmitSm(new SubmitSm(), () -> {
                    running.countDown();
                    await(release);
                });
            }
            assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
            var request = new SubmitSm();
            request.setSequenceNumber(101);
            var handler = new SmppServerSessionHandler<>(worker, 1L, null);
            worker.dispatchSubmitSm(request, () -> handler.handleSubmitSm(request));
            worker.stopAcceptingSubmitSm();
            release.countDown();
            worker.awaitSubmissionProcessing();
            assertThat(worker.responses).singleElement().satisfies(response -> {
                assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_SYSERR);
                assertThat(response.getSequenceNumber()).isEqualTo(101);
            });
        } finally {
            release.countDown();
            worker.stopAcceptingSubmitSm();
            worker.awaitSubmissionProcessing();
        }
    }

    @Test
    void legacySubmissionKeepsDirectProcessing() {
        var worker = new TestWorker(false);
        var processed = new AtomicBoolean();
        worker.dispatchSubmitSm(new SubmitSm(), () -> processed.set(true));
        assertThat(processed).isTrue();
        assertThat(worker.submissionExecutor).isNull();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Submission test gate timed out");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private static final class TestWorker extends SmppServerWorker<StandardMessage> {
        final List<SubmitSmResp> responses = new CopyOnWriteArrayList<>();

        TestWorker() {
            this(true);
        }

        TestWorker(boolean lifecycle) {
            keepOnRunning = true;
            if (lifecycle) {
                setIngressCoordinator(mock(OutboundCoordinator.class));
            }
            startSubmissionProcessing();
        }

        @Override
        public double getMaxRate(String account) {
            return 0;
        }

        @Override
        public void enqueueOut(Pdu response) {
            responses.add((SubmitSmResp) response);
        }
    }
}
