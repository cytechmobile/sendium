package gr.cytech.sendium.core.smpp.server;

import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.type.SmppProcessingException;
import gr.cytech.sendium.auth.CredentialFileWatcher;
import gr.cytech.sendium.util.ApplicationLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

import static gr.cytech.sendium.util.ApplicationLog.field;

public class BasicSmppAuthenticationProvider implements SmppAuthenticationProvider {
    private static final Logger logger = LoggerFactory.getLogger(BasicSmppAuthenticationProvider.class);
    private final SmppServerWorker worker;

    public BasicSmppAuthenticationProvider(SmppServerWorker worker) {
        this.worker = worker;
    }

    @Override
    public SmppSessionContext authenticate(String systemId, String password, String ipAddress) throws SmppProcessingException {
        if (systemId == null || password == null) {
            ApplicationLog.write(logger.atWarn(), "authenticateSmppBind", ApplicationLog.Status.ERROR,
                    field("reason", "missingSystemIdOrPassword"), field("ip", ipAddress));
            throw new SmppProcessingException(SmppConstants.STATUS_BINDFAIL);
        }

        Map<String, CredentialFileWatcher.Credential> credentials = worker.getWorkerResources().getCredentialFileWatcher().getValidCredentials();
        CredentialFileWatcher.Credential cred = credentials.get(systemId);

        if (cred == null || cred.type() != CredentialFileWatcher.CredentialType.SMPP) {
            ApplicationLog.write(logger.atWarn(), "authenticateSmppBind", ApplicationLog.Status.ERROR,
                    field("reason", "invalidSystemId"), field("ip", ipAddress));
            throw new SmppProcessingException(SmppConstants.STATUS_INVSYSID);
        }

        if (!password.equals(cred.password())) {
            ApplicationLog.write(logger.atWarn(), "authenticateSmppBind", ApplicationLog.Status.ERROR,
                    field("reason", "invalidPassword"), field("systemId", cred.systemId()), field("ip", ipAddress));
            throw new SmppProcessingException(SmppConstants.STATUS_INVPASWD);
        }

        if (!cred.isIpAllowed(ipAddress)) {
            ApplicationLog.write(logger.atWarn(), "authenticateSmppBind", ApplicationLog.Status.ERROR,
                    field("reason", "ipNotWhitelisted"), field("systemId", cred.systemId()), field("ip", ipAddress));
            throw new SmppProcessingException(SmppConstants.STATUS_BINDFAIL);
        }

        ApplicationLog.write(logger.atInfo(), "authenticateSmppBind", ApplicationLog.Status.SUCCESS,
                field("systemId", cred.systemId()), field("ip", ipAddress));

        return new BasicSmppSessionContext(worker, cred);
    }
}
