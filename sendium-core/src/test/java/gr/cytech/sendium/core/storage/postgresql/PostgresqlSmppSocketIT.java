package gr.cytech.sendium.core.storage.postgresql;

import com.cloudhopper.smpp.SmppBindType;
import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.SmppServerConfiguration;
import com.cloudhopper.smpp.SmppServerHandler;
import com.cloudhopper.smpp.SmppServerSession;
import com.cloudhopper.smpp.SmppSession;
import com.cloudhopper.smpp.SmppSessionConfiguration;
import com.cloudhopper.smpp.impl.DefaultSmppClient;
import com.cloudhopper.smpp.impl.DefaultSmppServer;
import com.cloudhopper.smpp.impl.DefaultSmppSessionHandler;
import com.cloudhopper.smpp.pdu.BaseBind;
import com.cloudhopper.smpp.pdu.BaseBindResp;
import com.cloudhopper.smpp.pdu.EnquireLink;
import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.pdu.SubmitSmResp;
import gr.cytech.sendium.conf.SendiumConfigurationProvider;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.DefaultOutboundCoordinator;
import gr.cytech.sendium.core.smpp.server.InEvent;
import gr.cytech.sendium.core.smpp.server.SmppServerSessionHandler;
import gr.cytech.sendium.core.smpp.server.SmppServerWorker;
import gr.cytech.sendium.core.smpp.server.SubmitSmProcessor;
import gr.cytech.sendium.core.storage.memory.MemoryRoutedWorkStore;
import gr.cytech.sendium.core.storage.memory.MemorySelectedRouterStore;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.vertx.core.transport.Transport;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.Timestamp;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(30)
class PostgresqlSmppSocketIT extends PostgresqlStorageITSupport {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void socketReaderRemainsAvailableWhileAdmissionWaitsForCommit(boolean shutdown) throws Exception {
        var gate = configure(new GatedSource());
        try (var pending = new PostgresqlPendingMessageStore(gate, 100);
             var coordinator = new DefaultOutboundCoordinator<>(pending,
                     new MemorySelectedRouterStore<>(pending, 100),
                     new MemoryRoutedWorkStore<StandardMessage>(100, message -> message), 100);
             var worker = new SocketWorker(coordinator)) {
            coordinator.start();
            var sockets = Transport.NIO.implementation();
            var boss = new MultiThreadIoEventLoopGroup(1, sockets.ioHandlerFactory());
            var io = new MultiThreadIoEventLoopGroup(1, sockets.ioHandlerFactory());
            var clientIo = new MultiThreadIoEventLoopGroup(1, sockets.ioHandlerFactory());
            var monitor = Executors.newSingleThreadScheduledExecutor();
            var client = new DefaultSmppClient(clientIo, monitor, sockets.channelFactory(false));
            DefaultSmppServer server = null;
            SmppSession session = null;
            var stopped = new FutureTask<>(worker::stopIngressAndDrainResponses);
            Thread shutdownThread = Thread.ofPlatform().name("socket-test-shutdown").unstarted(stopped);
            try {
                var serverConfig = new SmppServerConfiguration();
                serverConfig.setHost("127.0.0.1");
                serverConfig.setPort(freePort());
                serverConfig.setDefaultWindowSize(100);
                server = new DefaultSmppServer(serverConfig, new SmppServerHandler() {
                    @Override
                    public void sessionBindRequested(Long id, SmppSessionConfiguration config, BaseBind request) {
                        config.setName("socket-test");
                        config.getLoggingOptions().setLogPdu(false);
                        config.getLoggingOptions().setLogBytes(false);
                    }

                    @Override
                    public void sessionCreated(Long id, SmppServerSession created, BaseBindResp response) {
                        SubmitSmProcessor<StandardMessage> processor = (request, context, body, schedule) -> {
                            var message = message(source(), "socket-" + request.getSequenceNumber());
                            return new InEvent<>(message, request, 1, new Timestamp(System.currentTimeMillis()));
                        };
                        created.serverReady(new SmppServerSessionHandler<>(worker, id, created, null, processor));
                    }

                    @Override
                    public void sessionDestroyed(Long id, SmppServerSession destroyed) {
                    }
                }, null, boss, io, sockets.serverChannelFactory(false));
                server.start();
                var config = new SmppSessionConfiguration(SmppBindType.TRANSCEIVER, "socket-test", "test-only");
                config.setHost("127.0.0.1");
                config.setPort(serverConfig.getPort());
                config.setWindowSize(100);
                config.getLoggingOptions().setLogPdu(false);
                session = client.bind(config, new DefaultSmppSessionHandler());
                var admission = session.sendRequestPdu(submission(), 8_000, false);
                assertThat(gate.committing.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(admission.isDone()).isFalse();
                assertThat(count("message_source")).isZero();

                if (shutdown) {
                    shutdownThread.start();
                    awaitShutdownFence(shutdownThread);
                    var rejected = session.sendRequestPdu(submission(), 2_000, false);
                    assertThat(rejected.await(2_000)).as("shutdown rejection must not wait for database commit").isTrue();
                    var response = (SubmitSmResp) rejected.getResponse();
                    assertThat(response.getCommandStatus()).isEqualTo(SmppConstants.STATUS_SYSERR);
                    assertThat(response.getMessageId()).isNullOrEmpty();
                }

                // This response needs the very network reader that invoked submit_sm.
                var enquiry = session.sendRequestPdu(new EnquireLink(), 2_000, false);
                assertThat(enquiry.await(2_000)).as("network reader must not wait for database commit").isTrue();
                assertThat(enquiry.getResponse().getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
                assertThat(admission.isDone()).isFalse();
                if (shutdown) {
                    assertThat(stopped).isNotDone();
                }
                gate.proceed.countDown();
                assertThat(admission.await(5_000)).isTrue();
                assertThat(admission.getResponse().getCommandStatus()).isEqualTo(SmppConstants.STATUS_OK);
                var response = (SubmitSmResp) admission.getResponse();
                assertThat(pending.find(new gr.cytech.sendium.core.outbound.OutboundWork.SourceId(
                        UUID.fromString(response.getMessageId())))).isPresent();
                if (shutdown) {
                    assertThat(stopped.get(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(count("message_source")).isEqualTo(1);
                }
            } finally {
                gate.proceed.countDown();
                if (shutdownThread.getState() != Thread.State.NEW) {
                    shutdownThread.join();
                } else {
                    worker.awaitAdmissions();
                }
                if (session != null) {
                    session.destroy();
                }
                client.destroy(0, 100);
                if (server != null) {
                    server.destroy(0, 100);
                }
                boss.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).syncUninterruptibly();
                io.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).syncUninterruptibly();
                clientIo.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).syncUninterruptibly();
                monitor.shutdownNow();
                assertThat(monitor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        } finally {
            gate.proceed.countDown();
        }
    }

    private static SubmitSm submission() throws Exception {
        var submit = new SubmitSm();
        submit.setShortMessage("hello".getBytes(StandardCharsets.US_ASCII));
        return submit;
    }

    private static void awaitShutdownFence(Thread thread) throws InterruptedException {
        // With the first commit held, the shutdown thread parks at the lifecycle write lock.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (thread.getState() != Thread.State.WAITING && thread.isAlive() && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(thread.getState()).as("shutdown must be waiting for active admission").isEqualTo(Thread.State.WAITING);
    }

    private static int freePort() throws Exception {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static final class GatedSource extends PGSimpleDataSource {
        final CountDownLatch committing = new CountDownLatch(1);
        final CountDownLatch proceed = new CountDownLatch(1);
        final AtomicBoolean block = new AtomicBoolean(true);

        @Override
        public Connection getConnection() throws SQLException {
            var real = super.getConnection();
            var admission = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("prepareStatement") && args[0].toString().contains("INSERT INTO sendium.message_source")) {
                            admission.set(true);
                        }
                        if (method.getName().equals("commit") && admission.getAndSet(false) && block.compareAndSet(true, false)) {
                            committing.countDown();
                            if (!proceed.await(10, TimeUnit.SECONDS)) {
                                throw new SQLTransientConnectionException("injected socket commit gate timeout");
                            }
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
        }
    }

    private static final class SocketWorker extends SmppServerWorker<StandardMessage> implements AutoCloseable {
        SocketWorker(DefaultOutboundCoordinator<StandardMessage> coordinator) {
            keepOnRunning = true;
            logger = org.slf4j.LoggerFactory.getLogger(SocketWorker.class);
            configurationProvider = mock(SendiumConfigurationProvider.class);
            when(configurationProvider.getPrpt(anyString(), anyString())).thenReturn("off");
            setIngressCoordinator(coordinator);
            startSubmissionProcessing();
            outExecutor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(), Thread.ofVirtual().factory());
        }

        @Override
        public InEvent<StandardMessage> handleBeforeInsertMessageFiltering(InEvent<StandardMessage> event) {
            return event;
        }

        @Override
        public double getMaxRate(String account) {
            return 0;
        }

        @Override
        public String getCharsetGsm() {
            return "GSM";
        }

        boolean stopIngressAndDrainResponses() {
            stopAcceptingSubmitSm();
            awaitSubmissionProcessing();
            return stopExecutor(outExecutor, "out");
        }

        void awaitAdmissions() {
            awaitSubmissionProcessing();
        }

        @Override
        public void close() {
            awaitAdmissions();
            outExecutor.close();
        }
    }
}
