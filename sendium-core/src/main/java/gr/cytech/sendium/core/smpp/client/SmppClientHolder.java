package gr.cytech.sendium.core.smpp.client;

import com.cloudhopper.smpp.impl.DefaultSmppClient;
import gr.cytech.sendium.conf.SendiumConfigurationHandler;
import gr.cytech.sendium.core.smpp.SmppTransport;
import gr.cytech.sendium.util.ApplicationLog;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executors;

import static gr.cytech.sendium.util.ApplicationLog.field;

@ApplicationScoped
@RegisterForReflection(targets = { EpollSocketChannel.class, NioSocketChannel.class })
public class SmppClientHolder  {
    private static final Logger logger = LoggerFactory.getLogger(SmppClientHolder.class);
    private static final ApplicationLog.Outcome STARTED = () -> "started";

    protected DefaultSmppClient smppClient;
    protected int workerThreads = 4;
    protected int monitorThreads = 1;
    @Inject SendiumConfigurationHandler configurationProvider;

    public SmppClientHolder() {
    }

    @PostConstruct
    public void init() {
        doStart();
    }

    void onStop(@Observes ShutdownEvent ev) throws Exception {
        stop();
    }

    public DefaultSmppClient getSmppClient() {
        return smppClient;
    }

    protected void doStart() {
        var old = smppClient;
        var transport = SmppTransport.select(configurationProvider.getPrpt("res.smppClient.transport", "auto"));
        var sockets = transport.implementation();
        var elg = new MultiThreadIoEventLoopGroup(workerThreads,
                Thread.ofPlatform().name("SmppClientEngine-Worker-", 1)
                        .uncaughtExceptionHandler((t, e) -> ApplicationLog.write(logger.atWarn().setCause(e),
                                "SmppClientEngineWorker", ApplicationLog.Status.ERROR, field("reason", "uncaught-exception")))
                        .factory(),
                sockets.ioHandlerFactory());
        var monitor = Executors.newScheduledThreadPool(monitorThreads,
                Thread.ofVirtual().name("SmppClientEngine-Monitor-", 1)
                        .uncaughtExceptionHandler((t, e) -> ApplicationLog.write(logger.atWarn().setCause(e),
                                "SmppClientEngineMonitor", ApplicationLog.Status.ERROR, field("reason", "uncaught-exception")))
                        .factory());
        smppClient = new DefaultSmppClient(elg, monitor, sockets.channelFactory(false));
        closeEngine(old);
        ApplicationLog.write(logger.atInfo(), "smppClient", STARTED, field("transport", transport.name()));
    }

    public void stop() throws Exception {
        closeEngine(smppClient);
        smppClient = null;
        ApplicationLog.write(logger.atInfo(), "stoppedSmppClientEngine", ApplicationLog.Status.SUCCESS);
    }

    public static void closeEngine(DefaultSmppClient old) {
        if (old == null) {
            return;
        }
        old.destroy();
    }
}

