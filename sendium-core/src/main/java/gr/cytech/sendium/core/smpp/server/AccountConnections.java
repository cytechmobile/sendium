package gr.cytech.sendium.core.smpp.server;

import com.cloudhopper.smpp.SmppSession;
import gr.cytech.sendium.core.smpp.SmppConnectionManager;
import gr.cytech.sendium.util.ApplicationLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static gr.cytech.sendium.util.ApplicationLog.field;

public class AccountConnections extends SmppConnectionManager<SmppServerSessionHandler> {
    protected static final Logger logger = LoggerFactory.getLogger(AccountConnections.class);
    private final ServerConnections serverConnections;

    public AccountConnections() {
        super();
        serverConnections = new ServerConnections();
    }

    public AccountConnections(ServerConnections serverConnections) {
        super();
        this.serverConnections = serverConnections;
    }

    public void configMaxRate(String accountId) {
        try {
            for (SmppServerSessionHandler handler : handlers) {
                handler.configMaxRate(accountId);
            }
        } catch (Exception e) {
            ApplicationLog.write(logger.atWarn().setCause(e), "configureMaxRate", ApplicationLog.Status.ERROR);
        }
    }

    @Override
    protected void checkHandlerForInactivity(SmppServerSessionHandler handler, long now, int maxInactivityTime) {
        int currentInactiveTime = (int) (now - handler.getLastPduTimestamp()) / 60000;
        if (currentInactiveTime >= maxInactivityTime) {
            ApplicationLog.write(logger.atWarn(), "beginDestroyInactiveSmppSession", ApplicationLog.Status.SUCCESS,
                    field("side", "server"), field("systemId", handler.getSession().getConfiguration().getSystemId()),
                    field("inactiveMinutes", currentInactiveTime));
            if (handler.getSession() != null && SmppSession.Type.SERVER.equals(handler.getSession().getLocalType())) {
                handler.failActiveDlrBatches();
                handler.getSession().destroy();
                serverConnections.removeConnection(handler);
            }
        }
    }
}
