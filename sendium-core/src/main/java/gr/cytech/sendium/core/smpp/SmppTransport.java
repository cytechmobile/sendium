package gr.cytech.sendium.core.smpp;

import com.cloudhopper.smpp.SmppSocketTransport;
import gr.cytech.sendium.conf.SendiumConfigurationProvider;
import gr.cytech.sendium.util.ApplicationLog;
import io.vertx.core.transport.Transport;

import static gr.cytech.sendium.util.ApplicationLog.field;

public final class SmppTransport {
    private SmppTransport() {
    }

    public static Transport configured(SendiumConfigurationProvider configuration) {
        return select(configuration.getPrpt("smpp.transport", "auto"));
    }

    public static Transport select(String mode) {
        Transport transport = switch (SmppSocketTransport.select(mode)) {
            case EPOLL -> Transport.EPOLL;
            case NIO -> Transport.NIO;
            case IO_URING -> Transport.IO_URING;
        };
        if (transport == null || !transport.available()) {
            throw new IllegalStateException(ApplicationLog.format("smppTransport", ApplicationLog.Status.ERROR,
                    field("reason", "unavailable"), field("transport", mode)),
                    transport == null ? null : transport.unavailabilityCause());
        }
        return transport;
    }
}
