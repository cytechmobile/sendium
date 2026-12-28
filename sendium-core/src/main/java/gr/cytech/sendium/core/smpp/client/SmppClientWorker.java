package gr.cytech.sendium.core.smpp.client;

import com.cloudhopper.commons.charset.Charset;
import com.cloudhopper.commons.charset.CharsetUtil;
import com.cloudhopper.commons.util.HexUtil;
import com.cloudhopper.commons.util.StringUtil;
import com.cloudhopper.smpp.SmppBindType;
import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.SmppSessionConfiguration;
import com.cloudhopper.smpp.impl.DefaultSmppClient;
import com.cloudhopper.smpp.pdu.BaseSm;
import com.cloudhopper.smpp.pdu.DeliverSm;
import com.cloudhopper.smpp.pdu.EnquireLink;
import com.cloudhopper.smpp.pdu.PduResponse;
import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.ssl.SslConfiguration;
import com.cloudhopper.smpp.tlv.Tlv;
import com.cloudhopper.smpp.type.Address;
import com.cloudhopper.smpp.type.SmppInvalidArgumentException;
import com.cloudhopper.smpp.type.SmppTimeoutException;
import com.cloudhopper.smpp.util.DeliveryReceipt;
import com.cloudhopper.smpp.util.SmppUtil;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableBiMap;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.primitives.Ints;
import gr.cytech.sendium.conf.SendiumConfigurationProvider;
import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.queue.Queue;
import gr.cytech.sendium.core.smpp.SmppConnectionManager;
import gr.cytech.sendium.core.smpp.util.CustomCharset;
import gr.cytech.sendium.core.smpp.util.SmppServerUtil;
import gr.cytech.sendium.core.smpp.util.VFGRCharset;
import gr.cytech.sendium.core.worker.ClientDlr;
import gr.cytech.sendium.core.worker.ClientMo;
import gr.cytech.sendium.core.worker.DlrService;
import gr.cytech.sendium.core.worker.DlrStorageException;
import gr.cytech.sendium.core.worker.ForwardMoService;
import gr.cytech.sendium.core.worker.OutboundProvider;
import gr.cytech.sendium.core.worker.PostgresqlProviderCorrelationMap;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Correlation;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Key;
import gr.cytech.sendium.core.worker.RawProviderDlr;
import gr.cytech.sendium.core.worker.Tracker;
import gr.cytech.sendium.core.worker.WorkerType;
import gr.cytech.sendium.external.HealthCheckReport;
import gr.cytech.sendium.external.WorkerResourceProvider;
import gr.cytech.sendium.external.filter.FilterException;
import gr.cytech.sendium.external.filter.FilterStatusCodes;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.MessageFlexValue;
import gr.cytech.sendium.util.MessageTrace;
import gr.cytech.sendium.util.SecurityUtils;
import gr.cytech.sendium.util.TimeUtils;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static gr.cytech.sendium.core.smpp.client.SmppClientWorker.TYPE_SMPP_CLIENT;
import static gr.cytech.sendium.util.ApplicationLog.field;

@Dependent
@WorkerType(TYPE_SMPP_CLIENT)
public class SmppClientWorker<M extends StandardMessage> extends AbstractOutWorker<M>
        implements OutboundProvider<M> {
    public static final String TYPE_SMPP_CLIENT = "smppclient";
    public static final String CHARSET_HEX = "HEX";
    private static final ApplicationLog.Outcome RESPONSE = () -> "response";

    public final AtomicInteger msgRefNumGenerator = new AtomicInteger();
    public ScheduledThreadPoolExecutor reconnectionExecutor;
    public boolean connectionHealthCheck;

    static {
        CharsetUtil.charsets.put("ISO-10646-UCS-2", CharsetUtil.CHARSET_UCS_2);
        CharsetUtil.charsets.put("VFGR", new VFGRCharset());
    }

    protected final String[][] prms = {
            {"host", "localhost"}
            , {"port", "27777"}
            , {"username", "smsp"}
            , {"password", "psms"}
            , {"extra.hosts", ""}
            , {"backup.hosts", ""}
            , {"src.addr.ton", "2"}
            , {"src.addr.npi", "1"}
            , {"src.addr.autodetect", "true"}
            // WHY: TON 2 matches Kannel's default; SMPP TON 1 is the international type.
            , {"dest.addr.ton", "2"}
            , {"dest.addr.npi", "1"}
            , {"reconnection.threads", "1"}
            , {"connections.transceivers", "1"}
            , {"connections.transmitters", "0"}
            , {"connections.receivers", "0"}
            , {"windowSize", "100"}
            , {"con.tout", "10000"}
            , {"request.tout", "30000"}
            , {"window.monitor.interval.millis", "15000"}
            , {"enquire.link.interval.millis", "30000"}
            , {"enquire.link.consecutiveErrors", "1"}
            , {"enquire.link.noTrafficOnly", "false"}
            , {"reconnect.interval.millis", "60000"}
            , {"unbind.timeout.millis", "5000"}
            , {"counters", "true"}
            , {"log.bytes", "false"}
            , {"log.pdus", "false"}
            , {"log.pdus.exclude", SmppConstants.CMD_ID_ENQUIRE_LINK + "," + SmppConstants.CMD_ID_ENQUIRE_LINK_RESP}
            , {"print.resps", "false"}
            , {"print.mos", "false"}
            , {"systemType", ""}
            , {"addressRangeTon", ""}
            , {"addressRangeNpi", ""}
            , {"addressRange", ""}
            , {"interfaceVersion", String.valueOf(SmppConstants.VERSION_3_4)} // WHY: The wire values 52 and 51 mean SMPP 3.4 and 3.3.
            , {"service", ""}
            , {"priority", ""}
            , {"esm.class", ""}
            , {"esm.class.override", "false"}
            // WHY: WARNING: "GSM" charset works with CharsetUtil, not with new String(bytes, charset)
            // this is why our SmppServer defaults to GSM7 for gsm charset, because it uses new String
            , {"dcs.charset.map",
            SmppConstants.DATA_CODING_DEFAULT + "_" + CharsetUtil.NAME_GSM + "," +
                    SmppConstants.DATA_CODING_GSM + "_" + CharsetUtil.NAME_GSM + "," +
                    SmppConstants.DATA_CODING_LATIN1 + "_" + CharsetUtil.NAME_ISO_8859_1 + "," +
                    SmppConstants.DATA_CODING_UCS2 + "_" + CharsetUtil.NAME_UCS_2 + "," +
                    SmppConstants.DATA_CODING_8BIT + "_" + CHARSET_HEX}
            , {"dcs.charset.ext", ""}
            , {"msgType.dcs.map", StandardMessage.MSG_TEXT + "_" + SmppConstants.DATA_CODING_DEFAULT + "," +
                      StandardMessage.MSG_UCS2 + "_" + SmppConstants.DATA_CODING_UCS2 + "," + StandardMessage.MSG_BINARY + "_" + SmppConstants.DATA_CODING_8BIT}
            , {"dlr.charset.fixed", ""}
            , {"ccat.8bit", "true"}
            , {"msg.id.type", Integer.toString(MsgIdType.StringLiteral.ordinal())}
            , {"status.retry.worker", SmppConstants.STATUS_MSGQFUL + "," + SmppConstants.STATUS_THROTTLED}
            , {"status.retry.router", ""}
            , {"status.retry.router.removeHlr", "true"}
            , {"status.fail", ""}
            , {"status.default", NackHandlePolicy.RETRY_WORKER.name()}
            , {"registered.tlvs.submit", ""}
            , {"registered.tlvs.mo", ""}
            , {"registered.tlvs.dlr", ""}
            , {"msg.hash.prefix", ""}
            , {"ssl", "false"}
            , {"ssl.trustAll", "false"}
            , {"dlr.errcodes", ""}
            , {"resp.errcodes", ""}
            , {"local.bind.host", ""}
            , {"connection.healthcheck", "false"}
            , {"reconnection.stability.threshold.millis", "5000"}
            , {"forward.mo.url", ""}
            , {"forward.mo.format", "JSON"}
    };

    protected final SmppConnectionManager<SmppClientSessionHandler> sessionHandlers = new SmppConnectionManager<>();
    protected boolean retryRouterRemoveHlr;
    protected ImmutableMap<Byte, String> codingCharsetMap;
    protected ImmutableBiMap<Integer, Byte> codingMsgTypeMap;
    protected String fixedDlrCharset;
    protected ImmutableMap<String, String> dlrErrCodeMap;
    protected ImmutableMap<String, String> respErrCodeMap;
    protected ScheduledFuture<?> checkConnectionsFuture;
    protected ScheduledFuture<?> enquireLinksFuture;
    protected DefaultSmppClient smppClient;

    private int prmsIndex = 0;
    public final String[] _host = prms[prmsIndex++];
    public final String[] _port = prms[prmsIndex++];
    public final String[] _user = prms[prmsIndex++];
    public final String[] _pass = prms[prmsIndex++];
    public final String[] _extraHosts = prms[prmsIndex++];
    public final String[] _backupHosts = prms[prmsIndex++];
    public final String[] _srcAddrTon = prms[prmsIndex++];
    public final String[] _srcAddrNpi = prms[prmsIndex++];
    public final String[] _srcAddrAutodetect = prms[prmsIndex++];
    public final String[] _destAddrTon = prms[prmsIndex++];
    public final String[] _destAddrNpi = prms[prmsIndex++];
    public final String[] _reconnectionThreads = prms[prmsIndex++];
    public final String[] _transceivers = prms[prmsIndex++];
    public final String[] _transmitters = prms[prmsIndex++];
    public final String[] _receivers = prms[prmsIndex++];
    public final String[] _windowSize = prms[prmsIndex++];
    public final String[] _conTout = prms[prmsIndex++];
    public final String[] _requestTout = prms[prmsIndex++];
    public final String[] _windowMonitorInterval = prms[prmsIndex++];
    public final String[] _enquireLinkInterval = prms[prmsIndex++];
    public final String[] _enquireLinkErrors = prms[prmsIndex++];
    public final String[] _enquireLinkNoTrafficOnly = prms[prmsIndex++];
    public final String[] _reconnectInterval = prms[prmsIndex++];
    public final String[] _unbindTimeout = prms[prmsIndex++];
    public final String[] _counters = prms[prmsIndex++];
    public final String[] _logBytes = prms[prmsIndex++];
    public final String[] _logPdus = prms[prmsIndex++];
    public final String[] _logPdusExclude = prms[prmsIndex++];
    public final String[] _printResps = prms[prmsIndex++];
    public final String[] _printMos = prms[prmsIndex++];
    public final String[] _systemType = prms[prmsIndex++];
    public final String[] _addressRangeTon = prms[prmsIndex++];
    public final String[] _addressRangeNpi = prms[prmsIndex++];
    public final String[] _addressRange = prms[prmsIndex++];
    public final String[] _interfaceVersion = prms[prmsIndex++];
    public final String[] _service = prms[prmsIndex++];
    public final String[] _priority = prms[prmsIndex++];
    public final String[] _esmclass = prms[prmsIndex++];
    public final String[] _esmclassOverride = prms[prmsIndex++];
    public final String[] _codingsCharsets = prms[prmsIndex++];
    public final String[] _codingsCharsetsExtensions = prms[prmsIndex++];
    public final String[] _codingMsgType = prms[prmsIndex++];
    public final String[] _dlrCharsetFixed = prms[prmsIndex++];
    public final String[] _ccat8bit = prms[prmsIndex++];
    public final String[] _msgIdType = prms[prmsIndex++];
    public final String[] _statusRetryWorker = prms[prmsIndex++];
    public final String[] _statusRetryRouter = prms[prmsIndex++];
    public final String[] _statusRetryRouterRemoveHlr = prms[prmsIndex++];
    public final String[] _statusFail = prms[prmsIndex++];
    public final String[] _statusDefault = prms[prmsIndex++];
    public final String[] _tlvsSubmit = prms[prmsIndex++];
    public final String[] _tlvsMo = prms[prmsIndex++];
    public final String[] _tlvsDlr = prms[prmsIndex++];
    public final String[] _msgHashPrefix = prms[prmsIndex++];
    public final String[] _ssl = prms[prmsIndex++];
    public final String[] _sslTrustAll = prms[prmsIndex++];
    public final String[] _dlrErrCodes = prms[prmsIndex++];
    public final String[] _respErrCodes = prms[prmsIndex++];
    public final String[] _localBindHost = prms[prmsIndex++];
    public final String[] _connectionHealthCheck = prms[prmsIndex++];
    protected final String[] _reconnectionStabilityThreshold = prms[prmsIndex++];
    public final String[] _forwardMoUrl = prms[prmsIndex++];
    public final String[] _forwardMoFormat = prms[prmsIndex];

    private MessageFlexValue serviceType;
    private MessageFlexValue priority;
    private byte esmClass;
    private boolean esmClassOverride;
    private boolean srcAddrAutodetect;
    private byte srcAddrTon;
    private byte srcAddrNpi;
    private byte destAddrTon;
    private byte destAddrNpi;
    private MsgIdType msgIdType;
    private boolean printResps;
    private boolean printMos;
    private ImmutableSet<Integer> retryRouterStatusCodes;
    private ImmutableSet<Integer> retryWorkerStatusCodes;
    private ImmutableSet<Integer> failStatusCodes;
    private NackHandlePolicy defaultNackHandlePolicy;
    private ImmutableMap<String, Short> tlvsSubmit;
    private ImmutableMap<Short, String> tlvsMos;
    private ImmutableMap<Short, String> tlvsDlrs;
    private String messageHashPrefix;
    private HealthCheckReport healthCheckReport;
    private ProviderRequestMetrics providerMetrics;
    private ProviderCorrelationMap providerCorrelations;
    private Counter failedCorrelationWrites;
    private Counter failedRejectionReceiptOffers;

    protected SmppClientWorker() {
    }

    protected SmppClientWorker(
            SendiumConfigurationProvider configurationProvider,
            Queue routerQ,
            ScheduledThreadPoolExecutor reconnectionExecutor) {
        super(configurationProvider, routerQ);
        configurationProvider.loadDefaultParams(prms);
        suspendAuto = true;

        this.reconnectionExecutor = reconnectionExecutor;
        configServiceType();
        configPriority();
        configMsgIdType();
        configCharsetsAndCodings();
        configMessageTypesToDataCodings();
        configResponseStatusCodesHandling();
        configRegisteredTlvs();
        configPrintLevels();
        configMessageHashPrefix();
        configDlrsErrorCodeMapping();
        configRespErrorCodeMapping();
        configEsmClassOverride();
    }

    public SmppClientWorker(SendiumConfigurationProvider configurationProvider, String instName, Queue routerQ) {
        super(configurationProvider, instName, routerQ);
        prependInstanceName(prms);
        configurationProvider.loadDefaultParams(prms);

        suspendAuto = true;

        configSrcAddress();
        configConnectionHealthCheck();
        configDestAddress();
        configServiceType();
        configPriority();
        configEsmClass();
        configMsgIdType();
        configCharsetsAndCodings();
        configMessageTypesToDataCodings();
        configFixedDlrCharset();
        configResponseStatusCodesHandling();
        configRegisteredTlvs();
        configPrintLevels();
        configDlrsErrorCodeMapping();
        configRespErrorCodeMapping();
        configEsmClassOverride();

        reconnectionExecutor = new ScheduledThreadPoolExecutor(configurationProvider.getIntPrpt(_reconnectionThreads),
                Thread.ofVirtual().name(getFullName() + "-reconnectionThread-", 1)
                        .uncaughtExceptionHandler((t, e) -> ApplicationLog.write(logger.atWarn().setCause(e),
                                "reconnectionExecutor", ApplicationLog.Status.ERROR,
                                field("worker", getFullName()), field("reason", "uncaughtException")))
                        .factory());

        configMessageHashPrefix();

        checkAndGetHealthCheckReport();
        ApplicationLog.write(logger.atDebug(), "startedSmppClientWorker", ApplicationLog.Status.SUCCESS,
                field("worker", getFullName()));
    }

    /** CDI binds automatically; programmatic workers share one holder per registry before startup. */
    @Inject
    public void bindProviderMetrics(ProviderRequestMetrics metrics) {
        providerMetrics = metrics;
    }

    @Inject
    void bindProviderCorrelations(ProviderCorrelationMap correlations, MeterRegistry metrics) {
        providerCorrelations = correlations;
        failedCorrelationWrites = metrics.counter("sendium.dlr.correlation.write.failures");
        failedRejectionReceiptOffers = metrics.counter("sendium.dlr.forward.dropped", "reason", "provider_rejection_offer_failed");
    }

    public void setupInstance(SendiumConfigurationProvider cp, String instName, Queue<M> routerQueue) {
        super.setupInstance(cp, instName, routerQueue);
        prependInstanceName(prms);
        configurationProvider.loadDefaultParams(prms);

        suspendAuto = true;

        configSrcAddress();
        configConnectionHealthCheck();
        configDestAddress();
        configServiceType();
        configPriority();
        configEsmClass();
        configMsgIdType();
        configCharsetsAndCodings();
        configMessageTypesToDataCodings();
        configFixedDlrCharset();
        configResponseStatusCodesHandling();
        configRegisteredTlvs();
        configPrintLevels();
        configDlrsErrorCodeMapping();
        configRespErrorCodeMapping();
        configEsmClassOverride();

        reconnectionExecutor = new ScheduledThreadPoolExecutor(configurationProvider.getIntPrpt(_reconnectionThreads),
                Thread.ofVirtual().name(getFullName() + "-reconnectionThread-", 1)
                        .uncaughtExceptionHandler((t, e) -> ApplicationLog.write(logger.atWarn().setCause(e),
                                "reconnectionExecutor", ApplicationLog.Status.ERROR,
                                field("worker", getFullName()), field("reason", "uncaughtException")))
                        .factory());

        configMessageHashPrefix();

        checkAndGetHealthCheckReport();
    }

    @Override
    public void init(WorkerResourceProvider workerResourceProvider, Tracker<M> tracker) {
        super.init(workerResourceProvider, tracker);
        smppClient = workerResourceProvider.getSmppClientHolder().getSmppClient();
    }

    @Override
    public String getType() {
        return TYPE_SMPP_CLIENT;
    }

    @Override
    public boolean isMessageHandlingSynchronous() {
        return false;
    }

    @Override
    public Thread start() {
        // WHY: first connection check should be immediate (before worker threads start), so as to avoid losing
        // messages due to suspension for not having established connections
        suspendAuto = false;
        checkConnections();
        if (!isKeepOnRunning()) {
            return null;
        }
        scheduleConnectionsCheck();
        schedulePeriodicEnquireLinks();
        return super.start();
    }

    @Override
    public boolean stop() {
        try {
            reconnectionExecutor.shutdownNow();
        } catch (Exception e) {
            ApplicationLog.write(logger.atWarn().setCause(e), "shutdownInternalExecutors", ApplicationLog.Status.ERROR);
        }

        if (!sessionHandlers.isEmpty()) {
            try (var shutdownExecutor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name(getFullName() + "-shutdown-", 0).factory())) {
                List<Future<?>> shutdownTasks = new ArrayList<>();
                for (final SmppClientSessionHandler handler : sessionHandlers.getAllHandlers()) {
                    shutdownTasks.add(shutdownExecutor.submit(
                            (Runnable) () -> removeConnection(handler, true)));
                }

                for (var shutdownTask : shutdownTasks) {
                    try {
                        shutdownTask.get(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        ApplicationLog.write(logger.atWarn(), "awaitSmppConnectionShutdown", ApplicationLog.Status.ERROR,
                                field("reason", "timeout"), field("timeoutSeconds", 10));
                    }
                }
                shutdownExecutor.shutdownNow();
            }
        }

        return super.stop();
    }

    @Override
    public String getHashedMessageID(String messageId) {
        return SecurityUtils.generateMD5(messageHashPrefix.concat(messageId));
    }

    @Override
    public String getDlrProviderName() {
        return messageHashPrefix == null || messageHashPrefix.isBlank() ? getInstanceName() : messageHashPrefix;
    }

    @Override
    public boolean myPropertyChange(String key, String newValue, String oldValue) {
        if (key.equals(_srcAddrAutodetect[0]) ||
                key.equals(_srcAddrTon[0]) ||
                key.equals(_srcAddrNpi[0])) {
            configSrcAddress();
        } else if (key.equals(_destAddrTon[0]) ||
                key.equals(_destAddrNpi[0])) {
            configDestAddress();
        } else if (key.equals(_enquireLinkInterval[0])) {
            schedulePeriodicEnquireLinks();
        } else if (key.equals(_connectionHealthCheck[0])) {
            configConnectionHealthCheck();
        } else if (key.equals(_reconnectInterval[0]) ||
                key.equals(_transceivers[0]) ||
                key.equals(_transmitters[0]) ||
                key.equals(_receivers[0])) {
            scheduleConnectionsCheck();
        } else if (key.equals(_printResps[0])) {
            configPrintResps();
        } else if (key.equals(_printMos[0])) {
            configPrintMos();
        } else if (key.equals(_esmclass[0])) {
            configEsmClass();
        } else if (key.equals(_esmclassOverride[0])) {
            configEsmClassOverride();
        } else if (key.equals(_service[0])) {
            configServiceType();
        } else if (key.equals(_priority[0])) {
            configPriority();
        } else if (key.equals(_msgIdType[0])) {
            configMsgIdType();
        } else if (key.equals(_codingsCharsets[0]) || key.equals(_codingsCharsetsExtensions[0])) {
            configCharsetsAndCodings();
        } else if (key.equals(_codingMsgType[0])) {
            configMessageTypesToDataCodings();
        } else if (key.equals(_dlrCharsetFixed[0])) {
            configFixedDlrCharset();
        } else if (key.equals(_statusRetryWorker[0]) ||
                key.equals(_statusRetryRouter[0]) ||
                key.equals(_statusFail[0]) ||
                key.equals(_statusDefault[0]) ||
                key.equals(_statusRetryRouterRemoveHlr[0])
        ) {
            configResponseStatusCodesHandling();
        } else if (key.equals(_tlvsSubmit[0])) {
            configSubmitTlvs();
        } else if (key.equals(_tlvsMo[0])) {
            configMoTlvs();
        } else if (key.equals(_tlvsDlr[0])) {
            configDlrTlvs();
        } else if (key.equals(_dlrErrCodes[0])) {
            configDlrsErrorCodeMapping();
        } else if (key.equals(_respErrCodes[0])) {
            configRespErrorCodeMapping();
        } else if (key.equals(_logPdus[0]) || key.equals(_logBytes[0]) || key.equals(_logPdusExclude[0])) {
            for (var h : sessionHandlers.getAllHandlers()) {
                var opts = h.getSession().getConfiguration().getLoggingOptions();
                opts.setLogPdu(configurationProvider.getBlnPrpt(_logPdus));
                opts.setLogBytes(configurationProvider.getBlnPrpt(_logBytes));
                opts.setExcludeLogPdus(getExcludeLogPdus());
            }
        } else {
            return super.myPropertyChange(key, newValue, oldValue);
        }
        return true;
    }

    @Override
    public boolean isPause() {
        return super.isPause() || !verifyConnectivity();
    }

    @Override
    public M doMessage(int pThreadIndex, M pMsg) throws IOException {
        if (suspendAuto) {
            return handleMessageDuringSuspension(pMsg);
        }
        List<SubmitSm> requests;
        try {
            requests = generateSubmitRequest(pMsg);
        } catch (Exception e) {
            ApplicationLog.write(logger.atWarn().setCause(e), "generateSmppRequests", ApplicationLog.Status.ERROR,
                    MessageTrace.fields(pMsg));
            return pMsg;
        }
        SmppClientSessionHandler handler = getAvailableHandlerForSending();
        for (int i = 0; i < requests.size(); i++) {
            SubmitSm submitSm = requests.get(i);
            try {
                handler.getSession().sendRequestPdu(submitSm, configurationProvider.getLongPrpt(_requestTout), false);
                StandardMessage submittedMsg = submitSm.getReferenceObject() instanceof StandardMessage ?
                        (StandardMessage) submitSm.getReferenceObject() : pMsg;
                if (MessageTrace.shouldLog(configurationProvider, MessageTrace.EVENT_SUBMITTED)) {
                    ApplicationLog.write(logger.atInfo(), "submitToProvider", MessageTrace.Status.SUBMITTED,
                            MessageTrace.fields(submittedMsg, field("worker", getFullName()),
                                    field("part", (i + 1) + "/" + requests.size())));
                }
            } catch (Exception e) {
                if (i == 0) {
                    ApplicationLog.write(logger.atWarn().setCause(e), "sendSmppPart", ApplicationLog.Status.ERROR,
                            MessageTrace.fields(pMsg, field("part", "1/" + requests.size()), field("action", "retryMessage")));
                    return pMsg;
                } else {
                    StandardMessage msgPart = (StandardMessage) submitSm.getReferenceObject();
                    ApplicationLog.write(logger.atWarn().setCause(e), "sendSmppPart", ApplicationLog.Status.ERROR,
                            MessageTrace.fields(msgPart, field("part", (i + 1) + "/" + requests.size()), field("action", "requeuePart")));
                    enqueueNoExceptions((M) msgPart);
                }
            }
        }

        return null;
    }

    @Override
    public CompletionStage<Void> submitPrepared(M message, OutboundProvider.Retry<M> retry, boolean retryAttempt)
            throws Exception {
        if (message instanceof RawProviderDlr || message instanceof ClientDlr || message instanceof ClientMo) {
            throw new IllegalArgumentException("submitToProvider|error|reason:notAnOutboundSms");
        }
        if (!keepOnRunning || isPause()) {
            throw new IllegalStateException("Worker is stopped or paused: " + getFullName());
        }
        applyRateLimit();
        if (!keepOnRunning || isPause()) {
            throw new IllegalStateException("Worker stopped or paused while awaiting rate limit: " + getFullName());
        }
        String stat = stats.checkGetStats();
        if (stat != null) {
            ApplicationLog.write(logger.atInfo(), "reportWorkerStatistics", ApplicationLog.Status.SUCCESS, field("summary", stat));
        }
        message.outgateway = getFullName();
        String originalBody = doCharMap(message);
        try {
            if (printMsgs) {
                ApplicationLog.write(logger.atInfo(), "printWorkerMessage", ApplicationLog.Status.SUCCESS, field("message", message));
            }
            checkBeforeDoMessageFilters(message);
            return submitCoordinated(message, (payload, policy) -> retry.retry(payload, policy == NackHandlePolicy.RETRY_ROUTER),
                    retryAttempt, new CoordinatedSmppSubmission<>(true)).completion();
        } catch (FilterException failure) {
            message.body = originalBody;
            if (failure.getStatusCode() == FilterStatusCodes.DROP) {
                return CompletableFuture.completedStage(null);
            }
            M replacement = (M) Objects.requireNonNull(failure.getMessageObj(), "filter replacement");
            replacement.body = originalBody;
            boolean enqueueInstead = failure.getStatusCode() != FilterStatusCodes.RETRY;
            return CompletableFuture.completedStage(null).thenCompose(ignored ->
                    coordinatePreparationFailure(replacement, enqueueInstead, retry::retry));
        } catch (Exception failure) {
            message.body = originalBody;
            throw failure;
        }
    }

    /**
     * Submits lifecycle-owned work explicitly. Retry callbacks must retain the parent's ownership
     * and return a stage covering the replacement attempt, not merely its queue insertion.
     */
    public CoordinatedSmppSubmission<M> submitCoordinated(M message, CoordinatedRetry<M> retry, boolean retryAttempt)
            throws SmppInvalidArgumentException {
        return submitCoordinated(message, retry, retryAttempt, new CoordinatedSmppSubmission<>());
    }

    private CoordinatedSmppSubmission<M> submitCoordinated(M message, CoordinatedRetry<M> retry, boolean retryAttempt,
                                                           CoordinatedSmppSubmission<M> submission)
            throws SmppInvalidArgumentException {
        Objects.requireNonNull(retry, "retry");
        List<SubmitSm> requests = generateSubmitRequest(message);
        for (SubmitSm request : requests) {
            M payload = (M) request.getReferenceObject();
            var part = submission.add(payload);
            request.setReferenceObject(new CoordinatedResponse<>(part, retry));
        }
        submission.seal();
        for (int index = 0; index < requests.size(); index++) {
            SubmitSm request = requests.get(index);
            var response = (CoordinatedResponse<M>) request.getReferenceObject();
            response.part.startMetrics(providerMetrics, getFullName(), retryAttempt);
            try {
                sendCoordinatedRequest(request);
            } catch (Exception failure) {
                if (response.part.claimResponse(failure instanceof SmppTimeoutException ?
                        ProviderRequestMetrics.Result.TIMEOUT : ProviderRequestMetrics.Result.TRANSPORT_ERROR)) {
                    if (index == 0) {
                        response.part.finish(() -> coordinateFailure(message, true, (payload, router) ->
                                retry.retry(payload, router ? NackHandlePolicy.RETRY_ROUTER : NackHandlePolicy.RETRY_WORKER)));
                        for (int unsent = 1; unsent < requests.size(); unsent++) {
                            var replacement = (CoordinatedResponse<M>) requests.get(unsent).getReferenceObject();
                            replacement.part.claimResponse();
                            replacement.part.finish(response.part::completion);
                        }
                        break;
                    }
                    response.part.finish(() -> retry.retry(response.part.message, NackHandlePolicy.RETRY_WORKER));
                }
            }
        }
        return submission;
    }

    protected void sendCoordinatedRequest(SubmitSm request) throws Exception {
        getAvailableHandlerForSending().getSession().sendRequestPdu(
                request, configurationProvider.getLongPrpt(_requestTout), false);
    }

    boolean handleCoordinatedResponse(Object reference, int status, String responseMessageId, ProviderRequestMetrics.Result result) {
        if (!(reference instanceof CoordinatedResponse<?>)) {
            return false;
        }
        var response = (CoordinatedResponse<M>) reference;
        if (!response.part.claimResponse(result)) {
            return true;
        }
        M message = response.part.message;
        NackHandlePolicy policy = status == SmppConstants.STATUS_OK ? NackHandlePolicy.FAIL : findPolicyForStatusCode(status);
        if (status != SmppConstants.STATUS_OK && policy != NackHandlePolicy.FAIL) {
            if (policy == NackHandlePolicy.RETRY_ROUTER && retryRouterRemoveHlr && message.cnetwork > 0) {
                message.cnetwork = 0;
                message.outgateway = "";
            }
            response.part.finish(() -> coordinateFailure(message, policy == NackHandlePolicy.RETRY_WORKER,
                    (payload, router) -> response.retry.retry(payload,
                            router ? NackHandlePolicy.RETRY_ROUTER : NackHandlePolicy.RETRY_WORKER)));
        } else {
            response.part.finish(() -> coordinatedProviderHandoff(message, status, responseMessageId));
        }
        return true;
    }

    protected CompletionStage<Void> coordinatedProviderHandoff(M message, int status, String responseMessageId) {
        if (message.msgId < 0) {
            return CompletableFuture.completedStage(null);
        }
        String providerMessageId = getProviderMessageId(responseMessageId);
        if (status == SmppConstants.STATUS_OK && acceptedQueue() != null) {
            return recordProviderCorrelation(message, providerMessageId)
                    .thenCompose(ignored -> finishSuccessfulSubmission(message));
        }
        if (status == SmppConstants.STATUS_OK) {
            String hashed = getHashedMessageID(providerMessageId);
            if (message.dlrReturnMetadata != null && providerMessageId == null) {
                throw new IllegalStateException("Provider acceptance has no usable correlation ID");
            }
            message.extrid = providerMessageId;
            message.field1 = hashed;
            return messageTracker.handoffProviderAccepted(hashed, message, providerMessageId)
                    .thenCompose(ignored -> finishSuccessfulSubmission(message));
        } else {
            String errorCode = respErrCodeMap == null ? String.valueOf(StandardMessage.DLR_ERR_SMS_FAILED) :
                    respErrCodeMap.getOrDefault(String.valueOf(status), String.valueOf(StandardMessage.DLR_ERR_SMS_FAILED));
            if (acceptedQueue() != null) {
                offerProviderRejectionReceipt(message, providerMessageId, errorCode);
                return CompletableFuture.completedStage(null);
            }
            return messageTracker.handoffSubmissionFailure(message, providerMessageId, getHashedMessageID(providerMessageId),
                    String.valueOf(status), StandardMessage.DLR_STAT_FAILED, errorCode);
        }
    }

    private void offerProviderRejectionReceipt(M message, String providerMessageId, String errorCode) {
        if (message.dlrReturnMetadata == null) {
            return;
        }
        @SuppressWarnings("unchecked")
        M receipt = (M) ClientDlr.providerRejection(message, providerMessageId, errorCode);
        try {
            if (acceptedQueue().enqueue(receipt, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)) {
                return;
            }
        } catch (RuntimeException failure) {
            failedRejectionReceiptOffers.increment();
            ApplicationLog.write(logger.atWarn(), "providerRejectionDlr", ApplicationLog.Status.ERROR,
                    field("sourceId", message.serial), field("reason", "acceptedQueueUnavailable"),
                    field("failureType", failure.getClass().getSimpleName()));
            return;
        }
        failedRejectionReceiptOffers.increment();
        ApplicationLog.write(logger.atWarn(), "providerRejectionDlr", ApplicationLog.Status.ERROR,
                field("sourceId", message.serial), field("reason", "acceptedQueueRejected"));
    }

    private CompletionStage<Void> recordProviderCorrelation(M message, String providerMessageId) {
        if (providerMessageId == null || providerMessageId.isBlank()) {
            if (message.dlrReturnMetadata != null) {
                ApplicationLog.write(logger.atWarn(), "providerCorrelation", ApplicationLog.Status.ERROR,
                        field("sourceId", message.serial), field("worker", getFullName()), field("reason", "missingProviderMessageId"));
            }
            return CompletableFuture.completedStage(null);
        }
        message.extrid = providerMessageId;
        message.field1 = getHashedMessageID(providerMessageId);
        if (message.dlrReturnMetadata == null) {
            return CompletableFuture.completedStage(null);
        }
        try {
            var key = new Key(getDlrProviderName(), providerMessageId);
            var correlation = new Correlation(message.serial, message.dlrReturnMetadata, Instant.now());
            if (providerCorrelations instanceof PostgresqlProviderCorrelationMap postgres) {
                return postgres.putAsync(key, correlation).exceptionally(failure -> {
                    recordCorrelationWriteFailure(message, providerMessageId, failure);
                    return null;
                });
            }
            providerCorrelations.put(key, correlation);
        } catch (RuntimeException failure) {
            recordCorrelationWriteFailure(message, providerMessageId, failure);
        }
        return CompletableFuture.completedStage(null);
    }

    private void recordCorrelationWriteFailure(M message, String providerMessageId, Throwable failure) {
        // WHY: The provider already accepted the SMS; losing its receipt correlation must not retry submission.
        failedCorrelationWrites.increment();
        Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
        ApplicationLog.write(logger.atWarn(), "providerCorrelation", ApplicationLog.Status.ERROR,
                ApplicationLog.field("sourceId", MessageTrace.value(message.serial)),
                ApplicationLog.field("worker", MessageTrace.value(getFullName())),
                ApplicationLog.field("providerMessageId", MessageTrace.value(providerMessageId)),
                ApplicationLog.field("reason", "mapWriteFailed"),
                ApplicationLog.field("failureType", cause.getClass().getSimpleName()));
    }

    private CompletionStage<Void> finishSuccessfulSubmission(M message) {
        try {
            onMessageSuccess(message);
            return CompletableFuture.completedStage(null);
        } catch (IOException failure) {
            return CompletableFuture.failedStage(failure);
        }
    }

    public boolean checkConnectivity() {
        if (connectionHealthCheck) {
            return this.verifyConnectivity();
        }
        return true;
    }

    protected void configSrcAddress() {
        srcAddrAutodetect = configurationProvider.getBlnPrpt(_srcAddrAutodetect);
        srcAddrTon = (byte) configurationProvider.getIntPrpt(_srcAddrTon);
        srcAddrNpi = (byte) configurationProvider.getIntPrpt(_srcAddrNpi);
    }

    protected void configConnectionHealthCheck() {
        connectionHealthCheck = configurationProvider.getBlnPrpt(_connectionHealthCheck);
    }

    protected void configDestAddress() {
        destAddrTon = (byte) configurationProvider.getIntPrpt(_destAddrTon);
        destAddrNpi = (byte) configurationProvider.getIntPrpt(_destAddrNpi);
    }

    protected void configServiceType() {
        String serviceConfig = configurationProvider.getPrpt(_service);
        serviceType = Strings.isNullOrEmpty(serviceConfig) ? null : new MessageFlexValue(serviceConfig);
        ApplicationLog.write(logger.atDebug(), "configureSmppClient", ApplicationLog.Status.SUCCESS,
                field("key", "serviceType"), field("value", serviceType));
    }

    protected void configPriority() {
        String priorityConfig = configurationProvider.getPrpt(_priority);
        priority = Strings.isNullOrEmpty(priorityConfig) ? null : new MessageFlexValue(priorityConfig);
        ApplicationLog.write(logger.atDebug(), "configureSmppClient", ApplicationLog.Status.SUCCESS,
                field("key", "priority"), field("value", priority));
    }

    protected void configPrintResps() {
        printResps = configurationProvider.getBlnPrpt(_printResps);
        ApplicationLog.write(logger.atDebug(), "configureSmppClient", ApplicationLog.Status.SUCCESS,
                field("key", "print.resps"), field("value", printResps));
    }

    protected void configPrintMos() {
        printMos = configurationProvider.getBlnPrpt(_printMos);
        ApplicationLog.write(logger.atDebug(), "configureSmppClient", ApplicationLog.Status.SUCCESS,
                field("key", "print.mos"), field("value", printMos));
    }

    protected void configPrintLevels() {
        configPrintResps();
        configPrintMos();
    }

    protected void configEsmClassOverride() {
        esmClassOverride = configurationProvider.getBlnPrpt(_esmclassOverride);
    }

    protected void configEsmClass() {
        String esm = configurationProvider.getPrpt(_esmclass);
        if (esm == null || esm.isEmpty()) {
            esmClass = 0x03;
        } else {
            try {
                int esmInt = Integer.parseInt(esm);
                esmClass = (byte) esmInt;
            } catch (Exception e) {
                esmClass = 0x03;
                ApplicationLog.write(logger.atWarn(), "configureEsmClass", ApplicationLog.Status.ERROR,
                        field("reason", "invalidValue"), field("fallback", 3));
            }
        }

        ApplicationLog.write(logger.atDebug(), "configureEsmClass", ApplicationLog.Status.SUCCESS, field("esmClass", esmClass));
    }

    public void configMsgIdType() {
        String idType = configurationProvider.getPrpt(_msgIdType);
        if (idType == null || idType.isEmpty()) {
            msgIdType = MsgIdType.StringLiteral;
        } else {
            try {
                int msgIdTypeInt = Integer.parseInt(idType);
                msgIdType = MsgIdType.values()[msgIdTypeInt];
            } catch (Exception e) {
                msgIdType = MsgIdType.StringLiteral;
                ApplicationLog.write(logger.atWarn(), "configureMessageIdType", ApplicationLog.Status.ERROR,
                        field("reason", "invalidValue"), field("fallback", msgIdType.name()));
            }
        }

        ApplicationLog.write(logger.atDebug(), "configureMessageIdType", ApplicationLog.Status.SUCCESS,
                field("ordinal", msgIdType.ordinal()), field("type", msgIdType.name()));
    }

    public void configFixedDlrCharset() {
        String charset = configurationProvider.getPrpt(_dlrCharsetFixed);
        fixedDlrCharset = Strings.emptyToNull(charset);
        ApplicationLog.write(logger.atDebug(), "configureFixedDlrCharset", ApplicationLog.Status.SUCCESS,
                field("charset", fixedDlrCharset));
    }

    public void configCharsetsAndCodings() {
        Map<Byte, String> map = parseCodingCharsetString(configurationProvider.getPrpt(_codingsCharsets));
        if (map.isEmpty()) {
            ApplicationLog.write(logger.atWarn(), "configureCodingCharsets", ApplicationLog.Status.ERROR,
                    field("reason", "invalidMapping"), field("fallback", _codingsCharsets[1]));
            map = parseCodingCharsetString(_codingsCharsets[1]);
        }
        Map<Byte, String> overrides = parseCodingCharsetString(configurationProvider.getPrpt(_codingsCharsetsExtensions));
        if (!overrides.isEmpty()) {
            map.putAll(overrides);
        }
        this.codingCharsetMap = ImmutableMap.copyOf(map);
        ApplicationLog.write(logger.atDebug(), "configureCodingCharsets", ApplicationLog.Status.SUCCESS,
                field("mapping", codingCharsetMap));
    }

    public String getCharsetForDcs(byte dcs) {
        String charset = codingCharsetMap.get(dcs);
        if (charset == null) {
            charset = codingCharsetMap.get(SmppConstants.DATA_CODING_DEFAULT);
            if (charset == null) {
                charset = codingCharsetMap.get(SmppConstants.DATA_CODING_GSM);
                if (charset == null) {
                    charset = CharsetUtil.NAME_GSM;
                }
            }
        }
        return charset;
    }

    protected void configMessageTypesToDataCodings() {
        Map<Integer, Byte> map = new HashMap<>();
        String prop = configurationProvider.getPrpt(_codingMsgType);
        String[] mappings = prop.split(",");
        for (String mapping : mappings) {
            String[] typeDcs = mapping.split("_");
            try {
                map.put(Integer.parseInt(typeDcs[0]), Byte.parseByte(typeDcs[1]));
            } catch (Exception e) {
                ApplicationLog.write(logger.atWarn().setCause(e), "parseMessageTypeDataCoding", ApplicationLog.Status.ERROR,
                        field("mapping", mapping));
            }
        }
        codingMsgTypeMap = ImmutableBiMap.copyOf(map);
    }

    public byte getDcsForMessageType(int msgType) {
        Byte dcs = codingMsgTypeMap.get(msgType);
        if (dcs == null) {
            dcs = codingMsgTypeMap.get(StandardMessage.MSG_TEXT);
            if (dcs == null) {
                dcs = SmppConstants.DATA_CODING_DEFAULT;
            }
        }
        return dcs;
    }

    public int getMessageTypeFromDcs(byte dcs) {
        ImmutableBiMap<Byte, Integer> inv = codingMsgTypeMap.inverse();
        Integer res = inv.get(dcs);
        if (res == null) {
            res = inv.get(SmppConstants.DATA_CODING_DEFAULT);
            if (res == null) {
                res = inv.get(SmppConstants.DATA_CODING_GSM);
                if (res == null) {
                    res = StandardMessage.MSG_TEXT;
                }
            }
        }

        return res;
    }

    public void configResponseStatusCodesHandling() {
        configRetryRouterStatusCodes();
        configRetryWorkerStatusCodes();
        configFailStatusCodes();
        configDefaultNackHandlePolicy();
    }

    public void configRetryRouterStatusCodes() {
        this.retryRouterStatusCodes = parseStatusCodes(configurationProvider.getPrpt(_statusRetryRouter));
        this.retryRouterRemoveHlr = configurationProvider.getBlnPrpt(_statusRetryRouterRemoveHlr);
    }

    public void configRetryWorkerStatusCodes() {
        this.retryWorkerStatusCodes = parseStatusCodes(configurationProvider.getPrpt(_statusRetryWorker));
    }

    public void configFailStatusCodes() {
        this.failStatusCodes = parseStatusCodes(configurationProvider.getPrpt(_statusFail));
    }

    private ImmutableSet<Integer> parseStatusCodes(String statusCodes) {
        if (Strings.isNullOrEmpty(statusCodes)) {
            return ImmutableSet.of();
        } else {
            String[] statuses = statusCodes.split(",");
            Set<Integer> codes = new HashSet<>(statuses.length);
            for (String code : statuses) {
                try {
                    codes.add(Integer.parseInt(code.trim()));
                } catch (Exception e) {
                    ApplicationLog.write(logger.atWarn(), "parseStatusCode", ApplicationLog.Status.ERROR,
                            field("code", code), field("action", "skip"));
                }
            }
            return ImmutableSet.copyOf(codes);
        }
    }

    public void configDefaultNackHandlePolicy() {
        String policy = configurationProvider.getPrpt(_statusDefault);
        try {
            this.defaultNackHandlePolicy = NackHandlePolicy.valueOf(policy.toUpperCase());
        } catch (Exception e) {
            this.defaultNackHandlePolicy = NackHandlePolicy.valueOf(_statusDefault[1]);
            ApplicationLog.write(logger.atWarn(), "parseErrorStatusPolicy", ApplicationLog.Status.ERROR,
                    field("policy", policy), field("fallback", defaultNackHandlePolicy.name()));
        }
    }

    public void configRegisteredTlvs() {
        configSubmitTlvs();
        configMoTlvs();
        configDlrTlvs();
    }

    protected void configSubmitTlvs() {
        String tlvCsv = configurationProvider.getPrpt(_tlvsSubmit);
        this.tlvsSubmit = ImmutableMap.copyOf(parseTlvs(tlvCsv)
                .entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getValue, Map.Entry::getKey)));
        ApplicationLog.write(logger.atDebug(), "configureSmppTlvs", ApplicationLog.Status.SUCCESS,
                field("type", "submit"), field("property", tlvCsv), field("tlvs", tlvsSubmit));
    }

    protected void configMoTlvs() {
        String tlvCsv = configurationProvider.getPrpt(_tlvsMo);
        this.tlvsMos = parseTlvs(tlvCsv);
        ApplicationLog.write(logger.atDebug(), "configureSmppTlvs", ApplicationLog.Status.SUCCESS,
                field("type", "mo"), field("property", tlvCsv), field("tlvs", tlvsMos));
    }

    protected void configDlrTlvs() {
        String tlvCsv = configurationProvider.getPrpt(_tlvsDlr);
        this.tlvsDlrs = parseTlvs(configurationProvider.getPrpt(_tlvsDlr));
        ApplicationLog.write(logger.atDebug(), "configureSmppTlvs", ApplicationLog.Status.SUCCESS,
                field("type", "dlr"), field("property", tlvCsv), field("tlvs", tlvsDlrs));
    }

    private ImmutableMap<Short, String> parseTlvs(String tlvCsv) {
        if (Strings.isNullOrEmpty(tlvCsv)) {
            return ImmutableMap.of();
        }

        String[] tlvs = tlvCsv.split(",");
        ImmutableMap.Builder<Short, String> tlvMapBuilder = new ImmutableMap.Builder<>();
        for (String tlv : tlvs) {
            try {
                String trimmed = tlv.trim();
                short tag = Short.parseShort(trimmed.split("_")[1]);
                tlvMapBuilder.put(tag, trimmed);
            } catch (Exception e) {
                ApplicationLog.write(logger.atWarn(), "parseRegisteredTlv", ApplicationLog.Status.ERROR,
                        field("tlv", tlv), field("action", "ignore"));
            }
        }
        return tlvMapBuilder.build();
    }

    public void configMessageHashPrefix() {
        // WHY: Scope receipt correlation to the SMSC account because the provider can deliver a receipt to another worker instance.
        String prefix = configurationProvider.getPrpt(_msgHashPrefix);
        if (prefix == null || prefix.isBlank()) {
            this.messageHashPrefix = getInstanceName();
            ApplicationLog.write(logger.atDebug(), "configureMessageHashPrefix", ApplicationLog.Status.SUCCESS,
                    field("prefix", this.messageHashPrefix), field("source", "instanceName"));
        } else {
            this.messageHashPrefix = prefix;
            ApplicationLog.write(logger.atDebug(), "configureMessageHashPrefix", ApplicationLog.Status.SUCCESS, field("prefix", prefix));
        }
    }

    public void configDlrsErrorCodeMapping() {
        String errMappingsCsv = configurationProvider.getPrpt(_dlrErrCodes);
        if (Strings.isNullOrEmpty(errMappingsCsv)) {
            dlrErrCodeMap = ImmutableMap.of();
            return;
        }
        try {
            Map<String, String> errs = new HashMap<>();
            String[] errMappings = errMappingsCsv.split(",");
            for (String errMapping : errMappings) {
                String[] errCodes = errMapping.split("_");
                errs.put(errCodes[0], errCodes[1]);
            }
            dlrErrCodeMap = ImmutableMap.copyOf(errs);
            ApplicationLog.write(logger.atInfo(), "configureDlrErrorCodeMapping", ApplicationLog.Status.SUCCESS,
                    field("mapping", dlrErrCodeMap));
        } catch (Exception e) {
            ApplicationLog.write(logger.atWarn().setCause(e), "configureDlrErrorCodeMapping", ApplicationLog.Status.ERROR,
                    field("value", errMappingsCsv));
        }
    }

    public void configRespErrorCodeMapping() {
        String errMappingsCsv = configurationProvider.getPrpt(_respErrCodes);
        if (Strings.isNullOrEmpty(errMappingsCsv)) {
            respErrCodeMap = ImmutableMap.of();
            return;
        }
        try {
            Map<String, String> errs = new HashMap<>();
            String[] errMappings = errMappingsCsv.split(",");
            for (String errMapping : errMappings) {
                String[] errCodes = errMapping.split("_");
                errs.put(errCodes[0], errCodes[1]);
            }
            respErrCodeMap = ImmutableMap.copyOf(errs);
            ApplicationLog.write(logger.atInfo(), "configureResponseErrorCodeMapping", ApplicationLog.Status.SUCCESS,
                    field("mapping", respErrCodeMap));
        } catch (Exception e) {
            ApplicationLog.write(logger.atWarn().setCause(e), "configureResponseErrorCodeMapping", ApplicationLog.Status.ERROR,
                    field("value", errMappingsCsv));
        }
    }

    protected M handleMessageDuringSuspension(M msg) {
        return switch (suspensionPolicy) {
            case RETRY_ROUTER -> {
                onMessageFailed(msg);
                yield null;
            }
            case FAIL -> {
                failMessage(SmppConstants.STATUS_BINDFAIL, null, msg);
                yield null;
            }
            case SUSPEND -> {
                ApplicationLog.write(logger.atWarn(), "handleMessageDuringSuspension", ApplicationLog.Status.ERROR,
                        MessageTrace.fields(msg, field("policy", suspensionPolicy), field("reason", "unexpectedPolicy")));
                yield msg;
            }
        };
    }

    public List<SubmitSm> generateSubmitRequest(M pMsg) throws SmppInvalidArgumentException {
        List<SubmitSm> requests = new ArrayList<>();
        byte dataCoding = getDcsForMessageType(pMsg.type);
        String charset = getCharsetForDcs(dataCoding);
        byte[][] ccatBodies;
        if (CHARSET_HEX.equals(charset)) {
            ccatBodies = new byte[1][];
            ccatBodies[0] = HexUtil.toByteArray(Strings.nullToEmpty(pMsg.binheader).concat(pMsg.body));
        } else {
            if (Strings.isNullOrEmpty(pMsg.binheader)) {
                boolean ccat8Bit = configurationProvider.getBlnPrpt(_ccat8bit);
                int msgRefNum = generateMessageReferenceNumber(ccat8Bit);
                ccatBodies = SmppServerUtil.splitMessage(pMsg.body, charset, msgRefNum, ccat8Bit);
            } else {
                byte[] udh = HexUtil.toByteArray(pMsg.binheader);
                byte[] sm = CharsetUtil.encode(pMsg.body, charset);
                ccatBodies = new byte[1][];
                ccatBodies[0] = SmppServerUtil.mergeByteArrays(udh, sm);
            }
        }

        Address srcAddr = getSourceAddress(pMsg.from);
        String msgServiceType = serviceType == null ? null : serviceType.getValueFor(pMsg);
        byte msgPriority = 0;
        if (priority != null) {
            String msgPriorityStr = priority.getValueFor(pMsg);
            if (msgPriorityStr != null) {
                try {
                    msgPriority = Byte.parseByte(msgPriorityStr);
                } catch (Exception e) {
                    ApplicationLog.write(logger.atWarn(), "parseMessagePriority", ApplicationLog.Status.ERROR,
                            field("value", msgPriorityStr), field("fallback", 0));
                }
            }
        }

        for (byte[] shortText : ccatBodies) {
            SubmitSm submit = new SubmitSm();

            submit.setSourceAddress(srcAddr);
            submit.setDestAddress(new Address(destAddrTon, destAddrNpi, pMsg.to));

            submit.setRegisteredDelivery(pMsg.acked ?
                    SmppConstants.REGISTERED_DELIVERY_SMSC_RECEIPT_REQUESTED :
                    SmppConstants.REGISTERED_DELIVERY_SMSC_RECEIPT_NOT_REQUESTED);
            if (!esmClassOverride && (ccatBodies.length > 1 || (pMsg.binheader != null && !pMsg.binheader.isEmpty()))) {
                submit.setEsmClass(SmppConstants.ESM_CLASS_UDHI_MASK);
            }
            submit.setEsmClass((byte) (submit.getEsmClass() | esmClass));

            if (msgServiceType != null) {
                submit.setServiceType(msgServiceType);
            }
            submit.setDataCoding(dataCoding);
            submit.setShortMessage(shortText);
            if (pMsg.tlvs != null && !pMsg.tlvs.isEmpty() && !this.tlvsSubmit.isEmpty()) {
                pMsg.tlvs.forEach((key, value) -> {
                    Short tag = tlvsSubmit.get(key);
                    if (tag != null) {
                        submit.addOptionalParameter(new Tlv(tag, value.getBytes(StandardCharsets.UTF_8), key));
                    }
                });
            }

            if (priority != null) {
                submit.setPriority(msgPriority);
            }

            pMsg.smsSubmitCnt = ccatBodies.length;
            if (ccatBodies.length == 1 || requests.isEmpty()) {
                submit.setReferenceObject(pMsg);
            } else {
                submit.setReferenceObject(generateMessageReferenceForSubmitSm(pMsg, submit, charset));
            }

            requests.add(submit);
        }

        return requests;
    }

    public PduResponse parseDlrAndCreateResponse(DeliverSm deliverSm) {
        return parseDlrResponse(deliverSm, false).toCompletableFuture().join();
    }

    public boolean isDlrProcessingAsynchronous() {
        return messageTracker != null && messageTracker.isDlrProcessingAsynchronous();
    }

    public CompletionStage<PduResponse> parseDlrAndCreateResponseAsync(DeliverSm deliverSm) {
        return parseDlrResponse(deliverSm, true);
    }

    private CompletionStage<PduResponse> parseDlrResponse(DeliverSm deliverSm, boolean asynchronous) {
        try {
            final var from = deliverSm.getSourceAddress().getAddress();
            final var to = deliverSm.getDestAddress().getAddress();

            String charset;
            if (fixedDlrCharset != null) {
                charset = fixedDlrCharset;
            } else {
                charset = getCharsetForDcs(deliverSm.getDataCoding());
            }
            var dlrBody = CHARSET_HEX.equals(charset) ? new String(deliverSm.getShortMessage()) :
                    CharsetUtil.decode(deliverSm.getShortMessage(), charset);
            if (!Strings.isNullOrEmpty(dlrBody) && !charset.equals(CharsetUtil.NAME_GSM) && !dlrBody.startsWith("id:")) {
                try {
                    var gsmBody = CharsetUtil.decode(deliverSm.getShortMessage(), CharsetUtil.NAME_GSM);
                    if (!Strings.isNullOrEmpty(gsmBody) && gsmBody.startsWith("id:")) {
                        dlrBody = gsmBody;
                    }
                } catch (Exception e) {
                    ApplicationLog.write(logger.atWarn().setCause(e), "reparseDlrWithGsmCharset", ApplicationLog.Status.ERROR,
                            MessageTrace.pduFields(deliverSm));
                }
            }
            if (Strings.isNullOrEmpty(dlrBody)) {
                ApplicationLog.write(logger.atDebug(), "decodeDlrBody", ApplicationLog.Status.ERROR,
                        field("charset", charset), field("fallback", "defaultCharset"));
                dlrBody = new String(deliverSm.getShortMessage());
            }
            // WHY: the original parseShortMessage method will throw an exception if err field is more than 3 chars
            // among other validations it performs. The extended one does not throw exception for invalid fields
            var receipt = DeliveryReceipt.parseShortMessage(dlrBody, ZoneOffset.UTC, false, false);
            int state = SmppServerUtil.decodeFinalState(receipt.getState());
            if (dlrBody.length() > 159) {
                dlrBody = dlrBody.substring(0, 159);
            }
            String providerMessageId = decodeMessageID(true, receipt.getMessageId());
            if (Strings.isNullOrEmpty(providerMessageId)) {
                ApplicationLog.write(logger.atWarn(), "parseProviderDlr", ApplicationLog.Status.ERROR,
                        MessageTrace.pduFields(deliverSm, field("reason", "invalidProviderMessageId")));
                return CompletableFuture.completedFuture(deliverSm.createGenericNack(SmppConstants.STATUS_SYSERR));
            }
            if (!DlrService.isTerminalDlrState(state)) {
                ApplicationLog.write(logger.atDebug(), "ignoreIntermediateDlr", ApplicationLog.Status.SUCCESS,
                        field("state", state), field("providerMessageId", providerMessageId));
                return CompletableFuture.completedFuture(deliverSm.createResponse());
            }
            String errcode = extractErrorCode(receipt.getRawErrorCode(), receipt.getErrorCode());
            HashMap<String, String> tlvs = extractTlvs(this.tlvsDlrs, deliverSm);
            if (acceptedQueue() != null) {
                return CompletableFuture.completedFuture(offerRawProviderDlr(deliverSm, providerMessageId,
                        from, to, dlrBody, state, errcode, tlvs));
            }
            CompletionStage<Void> persisted;
            if (asynchronous) {
                persisted = messageTracker.createAndEnqueueDlrAsync(0, providerMessageId,
                        getHashedMessageID(providerMessageId), from, to, dlrBody, state, errcode, tlvs);
            } else {
                messageTracker.createAndEnqueueDLR(0, providerMessageId, getHashedMessageID(providerMessageId),
                        from, to, dlrBody, state, errcode, tlvs);
                persisted = CompletableFuture.completedFuture(null);
            }
            return persisted.handle((ignored, failure) -> {
                PduResponse response = deliverSm.createResponse();
                if (failure != null) {
                    ApplicationLog.write(logger.atWarn().setCause(failure), "persistProviderDlr", ApplicationLog.Status.ERROR,
                            field("providerMessageId", providerMessageId));
                    response.setCommandStatus(SmppConstants.STATUS_SYSERR);
                }
                return response;
            });
        } catch (DlrStorageException e) {
            ApplicationLog.write(logger.atWarn(), "processProviderReceipt", ApplicationLog.Status.ERROR,
                    MessageTrace.pduFields(deliverSm, field("reason", "dlrStorageUnavailable")));
            PduResponse resp = deliverSm.createResponse();
            resp.setCommandStatus(SmppConstants.STATUS_SYSERR);
            return CompletableFuture.completedFuture(resp);
        } catch (Exception e) {
            ApplicationLog.write(logger.atWarn().setCause(e), "parseProviderDlr", ApplicationLog.Status.ERROR,
                    MessageTrace.pduFields(deliverSm));
            PduResponse resp = deliverSm.createResponse();
            resp.setCommandStatus(SmppConstants.STATUS_SYSERR);
            return CompletableFuture.completedFuture(resp);
        }

    }

    private PduResponse offerRawProviderDlr(DeliverSm deliverSm, String providerMessageId, String from,
                                            String to, String body, int state, String errorCode, Map<String, String> tlvs) {
        PduResponse response = deliverSm.createResponse();
        var key = new Key(getDlrProviderName(), providerMessageId);
        @SuppressWarnings("unchecked")
        M raw = (M) new RawProviderDlr(key, from, to, body, state, errorCode, tlvs);
        try {
            if (!acceptedQueue().enqueue(raw, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)) {
                ApplicationLog.write(logger.atWarn(), "receiveDlr", ApplicationLog.Status.ERROR,
                        field("worker", getFullName()), field("providerMessageId", providerMessageId),
                        field("reason", "acceptedQueueRejected"));
                response.setCommandStatus(SmppConstants.STATUS_SYSERR);
            }
        } catch (RuntimeException failure) {
            ApplicationLog.write(logger.atWarn(), "receiveDlr", ApplicationLog.Status.ERROR,
                    field("worker", getFullName()), field("providerMessageId", providerMessageId),
                    field("reason", "acceptedQueueUnavailable"), field("failureType", failure.getClass().getSimpleName()));
            response.setCommandStatus(SmppConstants.STATUS_SYSERR);
        }
        return response;
    }

    protected String extractErrorCode(String rawErrcode, int intErrCode) {
        String mappedErrorCode = rawErrcode;
        int parsedErrorCode = intErrCode;
        if (dlrErrCodeMap != null && !dlrErrCodeMap.isEmpty()) {
            String errcode = dlrErrCodeMap.get(rawErrcode);
            if (Strings.isNullOrEmpty(errcode)) {
                errcode = dlrErrCodeMap.get(Integer.toString(intErrCode));
            }
            if (!Strings.isNullOrEmpty(errcode)) {
                try {
                    mappedErrorCode = errcode;
                    parsedErrorCode = Integer.parseInt(errcode);
                } catch (Exception ignored) {
                }
            }
        }

        try {
            return Integer.toString(SmppServerUtil.encodeErrorCode(parsedErrorCode));
        } catch (Exception e) {
            return mappedErrorCode;
        }
    }

    public PduResponse parseMoAndCreateResponse(BaseSm request) {
        String moForwardUrl = configurationProvider.getPrpt(_forwardMoUrl);
        var accepted = acceptedQueue();
        final StandardMessage mo = accepted == null ? new StandardMessage() :
                new ClientMo(moForwardUrl, moForwardFormat());
        byte[] data = request.getShortMessage();
        if (data == null || data.length == 0) {
            var messagePayloadTlv = request.getOptionalParameter(SmppConstants.TAG_MESSAGE_PAYLOAD);
            if (messagePayloadTlv != null) {
                data = messagePayloadTlv.getValue();
            }
        }
        String udh = null;
        if (SmppUtil.isUserDataHeaderIndicatorEnabled(request.getEsmClass())) {
            if (data == null || data.length == 0 || Byte.toUnsignedInt(data[0]) >= data.length) {
                var response = request.createResponse();
                response.setCommandStatus(SmppConstants.STATUS_INVMSGLEN);
                return response;
            }
            int udhLength = Byte.toUnsignedInt(data[0]);
            byte[] udhBytes = new byte[udhLength + 1];
            System.arraycopy(data, 0, udhBytes, 0, udhBytes.length);
            udh = HexUtil.toHexString(udhBytes);
            byte[] bodyBytes = new byte[data.length - udhBytes.length];
            System.arraycopy(data, udhBytes.length, bodyBytes, 0, bodyBytes.length);

            data = bodyBytes;
        }

        final byte requestDataCoding = request.getDataCoding();
        final String charset = getCharsetForDcs(requestDataCoding);
        final int smtype = getMessageTypeFromDcs(requestDataCoding);
        String text;
        if (CHARSET_HEX.equals(charset)) {
            text = HexUtil.toHexString(data);
        } else {
            text = CharsetUtil.decode(data, charset);
        }

        mo.tlvs = extractTlvs(this.tlvsMos, request);
        if (logger.isDebugEnabled() && this.debug && mo.tlvs != null) {
            if (logger.isDebugEnabled()) {
                ApplicationLog.write(logger.atDebug(), "addMoTlvs", ApplicationLog.Status.SUCCESS, MessageTrace.fields(mo));
            }
        }

        text = text.replace("\0", "");

        mo.from = request.getSourceAddress().getAddress();
        mo.to = request.getDestAddress().getAddress();
        mo.body = text;
        mo.binheader = udh;
        mo.type = smtype;
        mo.dcs = requestDataCoding;
        mo.acked = request.getRegisteredDelivery() != SmppConstants.REGISTERED_DELIVERY_SMSC_RECEIPT_NOT_REQUESTED;
        mo.timestamp = String.valueOf(new java.sql.Timestamp(System.currentTimeMillis()));
        if (getMessageTracker().getConfiguredMccMnc() > 0) {
            mo.cnetwork = getMessageTracker().getConfiguredMccMnc();
        }

        var response = request.createResponse();
        if (accepted != null) {
            mo.message_center = getInstanceName();
            mo.ingateway = getFullName();
            try {
                @SuppressWarnings("unchecked")
                M item = (M) mo;
                if (!accepted.enqueue(item, Queue.DEFAULT_ENQUEUE_TIMEOUT_MILLIS)) {
                    ApplicationLog.write(logger.atWarn(), "receiveMo", ApplicationLog.Status.ERROR,
                            field("sourceId", mo.serial), field("worker", getFullName()), field("reason", "acceptedQueueRejected"));
                    response.setCommandStatus(SmppConstants.STATUS_SYSERR);
                }
            } catch (RuntimeException failure) {
                ApplicationLog.write(logger.atWarn(), "receiveMo", ApplicationLog.Status.ERROR,
                        field("sourceId", mo.serial), field("worker", getFullName()), field("reason", "acceptedQueueUnavailable"),
                        field("failureType", failure.getClass().getSimpleName()));
                response.setCommandStatus(SmppConstants.STATUS_SYSERR);
            }
        } else if (moForwardUrl != null && !moForwardUrl.isEmpty()) {
            workerResources.getForwardMoService().forwardMo(moForwardUrl,
                    new ForwardMoService.MoContext(mo.from, mo.to, mo.body, mo.timestamp,
                            mo.ingateway, mo.message_center, request.getDataCoding()),
                    moForwardFormat());
        }

        return response;
    }

    private ForwardMoService.ForwardFormat moForwardFormat() {
        try {
            return ForwardMoService.ForwardFormat.valueOf(configurationProvider.getPrpt(_forwardMoFormat).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException failure) {
            return ForwardMoService.ForwardFormat.JSON;
        }
    }

    protected void routeMo(M msg) {
        msg.message_center = getInstanceName();
        msg.ingateway = getFullName();
        if (printMos) {
            ApplicationLog.write(logger.atInfo(), "enqueuingMo", ApplicationLog.Status.SUCCESS, field("message", msg));
        }

        while (true) {
            try {
                enqueueToRouter(msg);
                return;
            } catch (InterruptedException e) {
                TimeUtils.sleep(10, TimeUnit.MILLISECONDS);
            }
        }
    }

    public void handleResponse(SmppClientSessionHandler handler, int statusCode, String respMessageId, M msg) {
        if (printResps) {
            ApplicationLog.write(logger.atInfo(), "printProviderResponse", ApplicationLog.Status.SUCCESS,
                    field("providerStatus", statusCode), field("description", handler.lookupResultMessage(statusCode)),
                    field("providerMessageId", respMessageId), field("message", msg));
        }

        if (statusCode == SmppConstants.STATUS_OK) {
            successMessage(respMessageId, msg);
            return;
        }

        NackHandlePolicy policy = findPolicyForStatusCode(statusCode);

        switch (policy) {
            case RETRY_WORKER:
                logSubmitResponse(statusCode, respMessageId, msg);
                onMessageTemporaryFailed(msg);
                break;
            case RETRY_ROUTER:
                if (retryRouterRemoveHlr) {
                    if (msg.cnetwork > 0) {
                        msg.cnetwork = 0;
                        msg.outgateway = "";
                    }
                }
                logSubmitResponse(statusCode, respMessageId, msg);
                onMessageFailed(msg);
                break;
            case FAIL:
            default:
                failMessage(statusCode, respMessageId, msg);
                break;
        }
    }

    public NackHandlePolicy findPolicyForStatusCode(int statusCode) {
        NackHandlePolicy policy;
        if (isRetryWorkerStatusCode(statusCode)) {
            policy = NackHandlePolicy.RETRY_WORKER;
        } else if (isRetryRouterStatusCode(statusCode)) {
            policy = NackHandlePolicy.RETRY_ROUTER;
        } else if (isFailStatusCode(statusCode)) {
            policy = NackHandlePolicy.FAIL;
        } else {
            policy = defaultNackHandlePolicy;
        }
        return policy;
    }

    protected void successMessage(String respMessageId, M msg) {
        String providerMessageId = updateSendStatusAndProviderMessageId(respMessageId, msg);
        logSubmitResponse(SmppConstants.STATUS_OK, providerMessageId, msg);
        try {
            onMessageSuccess(msg);
        } catch (Exception e) {
            ApplicationLog.write(logger.atWarn().setCause(e), "messageSuccessCallback", ApplicationLog.Status.ERROR,
                    MessageTrace.fields(msg));
        }
    }

    public void failMessage(int commandStatus, String respMessageId, M msg) {
        failedMsgCounter.remove(msg.msgId);
        if (msg.msgId < 0) {
            return;
        }

        String providerMessageId = getProviderMessageId(respMessageId);
        msg.extrid = providerMessageId;
        logSubmitResponse(commandStatus, providerMessageId, msg);
        String hashedProviderMessageId = getHashedMessageID(providerMessageId);
        msg.field1 = hashedProviderMessageId;

        String errorCode;
        if (respErrCodeMap != null && !respErrCodeMap.isEmpty()) {
            errorCode = respErrCodeMap.getOrDefault(String.valueOf(commandStatus),
                    String.valueOf(StandardMessage.DLR_ERR_SMS_FAILED));
        } else {
            errorCode = String.valueOf(StandardMessage.DLR_ERR_SMS_FAILED);
        }

        try {
            messageTracker.createAndEnqueueSubmissionFailure(
                    msg, providerMessageId, hashedProviderMessageId, "" + commandStatus,
                    StandardMessage.DLR_STAT_FAILED, errorCode, null);
        } catch (DlrStorageException e) {
            // WHY: A submit_sm_resp cannot be rejected or retried by this client. Keep the session callback alive and
            // avoid losing the upstream connection as well.
            ApplicationLog.write(logger.atError(), "persistSubmissionFailureDlr", ApplicationLog.Status.ERROR,
                    MessageTrace.fields(msg, field("providerMessageId", providerMessageId), field("detail", e.getMessage())));
        }
    }

    protected void logSubmitResponse(int statusCode, String providerMessageId, M msg) {
        if (MessageTrace.shouldLog(configurationProvider, MessageTrace.EVENT_SUBMIT_RESPONSE)) {
            ApplicationLog.write(logger.atInfo(), "submitToProvider", RESPONSE,
                    MessageTrace.fields(msg, field("worker", getFullName()), field("providerStatus", statusCode),
                            field("providerMessageId", providerMessageId)));
        }
    }

    public String updateSendStatusAndProviderMessageId(String respMessageId, M msg) {
        if (msg.msgId < 0) {
            return null;
        }
        final String providerMessageId = getProviderMessageId(respMessageId);
        if (providerMessageId == null) {
            ApplicationLog.write(logger.atWarn(), "recordProviderAcceptance", ApplicationLog.Status.ERROR,
                    MessageTrace.fields(msg, field("reason", "missingUsableProviderMessageId")));
            return null;
        }
        final String hashedProviderMessageId = getHashedMessageID(providerMessageId);
        int size = getThreadCount();

        try {
            updateSendStatusAndExtID(hashedProviderMessageId, msg, providerMessageId);
        } catch (DlrStorageException e) {
            // WHY: The SMSC has already produced its response, so there is no protocol acknowledgement available to
            // request a retry. Isolate the storage failure from Cloudhopper's response callback.
            ApplicationLog.write(logger.atError(), "recordProviderAcceptance", ApplicationLog.Status.ERROR,
                    MessageTrace.fields(msg, field("providerMessageId", providerMessageId), field("detail", e.getMessage())));
        }
        return providerMessageId;
    }

    private String getProviderMessageId(String responseMessageId) {
        return responseMessageId == null || responseMessageId.isBlank() ?
                null : decodeMessageID(false, responseMessageId);
    }

    protected StandardMessage generateMessageReferenceForSubmitSm(M original, SubmitSm submitSm, String charset) {
        M msg;
        try {
            msg = (M) original.clone();
        } catch (CloneNotSupportedException e) {
            ApplicationLog.write(logger.atWarn(), "cloneOriginalMessage", ApplicationLog.Status.ERROR, field("fallback", "original"));
            return original;
        }
        boolean ccat8Bit = configurationProvider.getBlnPrpt(_ccat8bit);
        byte[] sm = submitSm.getShortMessage();
        byte[] udh = new byte[ccat8Bit ? 6 : 7];
        System.arraycopy(sm, 0, udh, 0, udh.length);
        msg.binheader = HexUtil.toHexString(udh);
        byte[] body = new byte[sm.length - udh.length];
        System.arraycopy(sm, udh.length, body, 0, body.length);
        msg.body = CharsetUtil.decode(body, charset);
        msg.ddt = msg.msgId;
        msg.msgId = -1;

        return msg;
    }

    public int generateMessageReferenceNumber(boolean ccat8bit) {
        int newVal = msgRefNumGenerator.incrementAndGet();
        return ccat8bit ? (byte) newVal : (short) newVal;
    }

    public String decodeMessageID(boolean dlr, String messageId) {
        String decoded;
        if (MsgIdType.StringLiteral.equals(msgIdType)) {
            decoded = messageId;
        } else if ((!dlr && MsgIdType.SubmitRespDecDlrHex.equals(msgIdType)) ||
                (dlr && MsgIdType.SubmitRespHexDlrDec.equals(msgIdType))) {
            try {
                decoded = new BigInteger(messageId).toString();
            } catch (Exception e) {
                ApplicationLog.write(logger.atWarn(), "decodeProviderMessageId", ApplicationLog.Status.ERROR,
                        field("providerMessageId", messageId), field("radix", 10), field("action", "skipDecoding"));
                return messageId;
            }
        } else {
            try {
                decoded = new BigInteger(messageId, 16).toString();
            } catch (Exception e) {
                ApplicationLog.write(logger.atWarn(), "decodeProviderMessageId", ApplicationLog.Status.ERROR,
                        field("providerMessageId", messageId), field("radix", 16), field("action", "skipDecoding"));
                return messageId;
            }
        }
        ApplicationLog.write(logger.atDebug(), "decodeProviderMessageId", ApplicationLog.Status.SUCCESS,
                field("providerMessageId", messageId), field("decodedId", decoded));
        return decoded;
    }

    public Address getSourceAddress(String from) {
        byte srcTon = srcAddrTon;
        byte srcNpi = srcAddrNpi;
        if (srcAddrAutodetect) {
            if (!StringUtil.containsOnlyDigits(from)) {
                srcTon = SmppConstants.TON_ALPHANUMERIC;
                srcNpi = SmppConstants.NPI_UNKNOWN;
            }
        }

        return new Address(srcTon, srcNpi, from);
    }

    public MessageFlexValue getServiceType() {
        return serviceType;
    }

    public byte getEsmClass() {
        return esmClass;
    }

    public void setEsmClass(byte esmClass) {
        this.esmClass = esmClass;
    }

    public boolean isSrcAddrAutodetect() {
        return srcAddrAutodetect;
    }

    public byte getSrcAddrTon() {
        return srcAddrTon;
    }

    public byte getSrcAddrNpi() {
        return srcAddrNpi;
    }

    public byte getDestAddrTon() {
        return destAddrTon;
    }

    public byte getDestAddrNpi() {
        return destAddrNpi;
    }

    public SuspensionPolicy getSuspensionPolicy() {
        return suspensionPolicy;
    }

    public ImmutableSet<Integer> getRetryRouterStatusCodes() {
        return retryRouterStatusCodes;
    }

    public boolean isRetryRouterStatusCode(int statusCode) {
        return retryRouterStatusCodes.contains(statusCode);
    }

    public ImmutableSet<Integer> getRetryWorkerStatusCodes() {
        return retryWorkerStatusCodes;
    }

    public boolean isRetryWorkerStatusCode(int statusCode) {
        return retryWorkerStatusCodes.contains(statusCode);
    }

    public ImmutableSet<Integer> getFailStatusCodes() {
        return failStatusCodes;
    }

    public boolean isFailStatusCode(int statusCode) {
        return failStatusCodes.contains(statusCode);
    }

    public NackHandlePolicy getDefaultNackHandlePolicy() {
        return defaultNackHandlePolicy;
    }

    public int getMaxConsecutiveFailedEnquireLinksBeforeReconnecting() {
        return configurationProvider.getIntPrpt(_enquireLinkErrors);
    }

    public ImmutableMap<String, Short> getTlvsSubmit() {
        return tlvsSubmit;
    }

    public ImmutableMap<Short, String> getTlvsMos() {
        return tlvsMos;
    }

    public ImmutableMap<Short, String> getTlvsDlrs() {
        return tlvsDlrs;
    }

    public String getHost() {
        return configurationProvider.getPrpt(_host);
    }

    public int getPort() {
        return configurationProvider.getIntPrpt(_port);
    }

    public int getWindowSize() {
        return configurationProvider.getIntPrpt(_windowSize);
    }

    public String getUsername() {
        return configurationProvider.getPrpt(_user);
    }

    public SmppConnectionManager<SmppClientSessionHandler> getSessionHandlers() {
        return sessionHandlers;
    }

    public SmppClientSessionHandler getAvailableHandlerForSending() {
        return sessionHandlers.getAvailableHandlerForSending();
    }

    public void setEsmClassOverride(boolean esmClassOverride) {
        this.esmClassOverride = esmClassOverride;
    }

    public ScheduledExecutorService getSuspensionMonitorExecutor() {
        return suspensionMonitorExecutor;
    }

    public Set<Integer> getExcludeLogPdus() {
        var exclude = configurationProvider.getPrpt(_logPdusExclude);
        if (Strings.isNullOrEmpty(exclude)) {
            return null;
        }
        var cmdIds = exclude.split(",");
        return Arrays.stream(cmdIds).map(Ints::tryParse).filter(Objects::nonNull).collect(Collectors.toSet());
    }

    public void scheduleConnectionsCheck() {
        if (checkConnectionsFuture != null) {
            checkConnectionsFuture.cancel(true);
            checkConnectionsFuture = null;
        }

        checkConnectionsFuture = reconnectionExecutor.scheduleWithFixedDelay(
                this::checkConnections,
                0,
                configurationProvider.getLongPrpt(_reconnectInterval),
                TimeUnit.MILLISECONDS);
    }

    public void schedulePeriodicEnquireLinks() {
        if (enquireLinksFuture != null) {
            enquireLinksFuture.cancel(true);
            enquireLinksFuture = null;
        }

        long enquireLinksIntervalMs = configurationProvider.getLongPrpt(_enquireLinkInterval);
        if (enquireLinksIntervalMs <= 0) {
            ApplicationLog.write(logger.atInfo(), "disableEnquireLinks", ApplicationLog.Status.SUCCESS,
                    field("reason", "nonPositiveInterval"), field("intervalMs", enquireLinksIntervalMs));
            return;
        }

        enquireLinksFuture = reconnectionExecutor.scheduleWithFixedDelay(
                this::enquireLinks, enquireLinksIntervalMs, enquireLinksIntervalMs, TimeUnit.MILLISECONDS);
    }

    public boolean addConnection(ConnectionInfo connectionInfo) {
        SmppSessionConfiguration configuration = new SmppSessionConfiguration();
        configuration.setWindowSize(configurationProvider.getIntPrpt(_windowSize));
        configuration.setName(getFullName() + "." + connectionInfo.bindType.name() + ".ThreadSession." + (sessionHandlers.size() + 1));
        configuration.setType(connectionInfo.bindType);
        configuration.setHost(connectionInfo.host);
        configuration.setPort(connectionInfo.port);
        configuration.setConnectTimeout(configurationProvider.getLongPrpt(_conTout));
        configuration.setBindTimeout(configurationProvider.getLongPrpt(_requestTout));
        configuration.setSystemId(configurationProvider.getPrpt(_user));
        configuration.setPassword(configurationProvider.getPrpt(_pass));
        configuration.getLoggingOptions().setLogBytes(configurationProvider.getBlnPrpt(_logBytes));
        configuration.getLoggingOptions().setLogPdu(configurationProvider.getBlnPrpt(_logPdus));
        configuration.getLoggingOptions().setExcludeLogPdus(getExcludeLogPdus());
        String packageName = SmppClientWorker.class.getPackageName();
        configuration.getLoggingOptions().setLoggerName(packageName + "." + getInstanceName());
        configuration.setRequestExpiryTimeout(configurationProvider.getLongPrpt(_requestTout));
        configuration.setWindowMonitorInterval(configurationProvider.getLongPrpt(_windowMonitorInterval));
        configuration.setCountersEnabled(configurationProvider.getBlnPrpt(_counters));
        configuration.setSystemType(configurationProvider.getPrpt(_systemType));
        String clientBindHost = configurationProvider.getPrpt(_localBindHost);
        if (!Strings.isNullOrEmpty(clientBindHost)) {
            configuration.setClientBindHost(clientBindHost);
        }
        String iv = configurationProvider.getPrpt(_interfaceVersion);

        if (configurationProvider.getBlnPrpt(_ssl)) {
            SslConfiguration sslConfig = new SslConfiguration();
            sslConfig.setTrustAll(configurationProvider.getBlnPrpt(_sslTrustAll));

            configuration.setSslConfiguration(sslConfig);
        }

        if (iv != null && !iv.isEmpty()) {
            byte interfaceVersion;
            try {
                interfaceVersion = Byte.parseByte(iv);
            } catch (Exception e) {
                ApplicationLog.write(logger.atWarn(), "parseSmppInterfaceVersion", ApplicationLog.Status.ERROR,
                        field("version", iv), field("fallback", "3.4"));
                interfaceVersion = SmppConstants.VERSION_3_4;
            }
            configuration.setInterfaceVersion(interfaceVersion);
        }
        try {
            var addrRange = new Address();
            if (!Strings.isNullOrEmpty(configurationProvider.getPrpt(_addressRangeTon))) {
                addrRange.setTon(Byte.parseByte(configurationProvider.getPrpt(_addressRangeTon)));
            }
            if (!Strings.isNullOrEmpty(configurationProvider.getPrpt(_addressRangeNpi))) {
                addrRange.setNpi(Byte.parseByte(configurationProvider.getPrpt(_addressRangeNpi)));
            }
            if (!Strings.isNullOrEmpty(configurationProvider.getPrpt(_addressRange))) {
                addrRange.setAddress(configurationProvider.getPrpt(_addressRange));
            }
            configuration.setAddressRange(addrRange);
        } catch (NumberFormatException e) {
            ApplicationLog.write(logger.atError(), "configureAddressRangeTonNpi", ApplicationLog.Status.ERROR,
                    field("reason", "invalidByteValue"), field("detail", e.getMessage()));
        }
        try {
            final var handler = new SmppClientSessionHandler(this, connectionInfo);
            final var client = smppClient;
            final var session = client.bind(configuration, handler);
            if (session == null || !session.isBound()) {
                if (session != null) {
                    try {
                        session.destroy();
                    } catch (Exception e) {
                        ApplicationLog.write(logger.atWarn().setCause(e), "destroyUnboundSmppSession", ApplicationLog.Status.ERROR);
                    }
                }
                throw new Exception("null session returned from bind");
            } else {
                ApplicationLog.write(logger.atInfo(), "establishedSmppConnection", ApplicationLog.Status.SUCCESS,
                        field("host", connectionInfo.host()), field("port", connectionInfo.port()),
                        field("bindType", connectionInfo.bindType()), field("type", connectionInfo.type()));
            }
            handler.setSession(session);

            return sessionHandlers.add(handler);

        } catch (Exception e) {
            ApplicationLog.write(logger.atWarn(), "addSmppConnection", ApplicationLog.Status.ERROR,
                    field("host", connectionInfo.host()), field("port", connectionInfo.port()),
                    field("bindType", connectionInfo.bindType()), field("type", connectionInfo.type()),
                    field("detail", e.getMessage()));
        }

        return false;
    }

    public boolean removeConnection(SmppClientSessionHandler handler, boolean unbind) {
        return removeConnection(handler, unbind, false);
    }

    public boolean removeConnection(SmppClientSessionHandler handler, boolean unbind, boolean checkConnectivity) {
        if (handler == null) {
            return false;
        }

        sessionHandlers.remove(handler);

        if (handler.getSession() != null) {
            if (unbind) {
                try {
                    handler.getSession().unbind(configurationProvider.getIntPrpt(_unbindTimeout));
                } catch (Exception e) {
                    ApplicationLog.write(logger.atWarn(), "unbindSmppSession", ApplicationLog.Status.ERROR,
                            field("action", "destroySession"));
                }
            }
            handler.getSession().destroy();
        }

        boolean shouldRetryImmediately = checkConnectivity;
        if (checkConnectivity) {
            long lifespan = System.currentTimeMillis() - handler.getSessionStartTime();
            long threshold = configurationProvider.getIntPrpt(_reconnectionStabilityThreshold);
            if (threshold > 0 && lifespan < threshold) {
                if (debug) {
                    ApplicationLog.write(logger.atInfo(), "unstableSmppConnection", ApplicationLog.Status.ERROR,
                            field("worker", getFullName()), field("lifespanMs", lifespan), field("action", "deferRetry"));
                }
                shouldRetryImmediately = false;
            }
        }

        if (shouldRetryImmediately && !verifyConnectivity() && !suspendAuto) {
            reconnectionExecutor.submit(this::checkConnections);
        }

        return true;
    }

    public boolean verifyConnectivity() {
        for (var handler : sessionHandlers.getAllHandlers()) {
            if (handler.isSessionBound()) {
                var bt = handler.getSession().getBindType();
                if (bt == SmppBindType.TRANSCEIVER || bt == SmppBindType.TRANSMITTER) {
                    return true;
                }
            }
        }

        return false;
    }

    public ConnectionConfiguration getConnectionsConfiguration() {
        var config = new ConnectionConfiguration();
        int transceivers = configurationProvider.getIntPrpt(_transceivers);
        int transmitters = configurationProvider.getIntPrpt(_transmitters);
        int receivers = configurationProvider.getIntPrpt(_receivers);

        String normalHost = configurationProvider.getPrpt(_host);
        int normalPort = configurationProvider.getIntPrpt(_port);
        var extraHosts = parseConnectionValue(configurationProvider.getPrpt(_extraHosts));
        var backupHosts = parseConnectionValue(configurationProvider.getPrpt(_backupHosts));

        if (transceivers > 0) {
            config.increaseCounter(new ConnectionInfo(SmppBindType.TRANSCEIVER, normalHost, normalPort, ConnectionType.NORMAL), transceivers);
            for (var extra : extraHosts) {
                config.increaseCounter(new ConnectionInfo(SmppBindType.TRANSCEIVER, extra.host, extra.port, ConnectionType.EXTRA), transceivers);
            }
            for (var backup : backupHosts) {
                config.increaseCounter(new ConnectionInfo(SmppBindType.TRANSCEIVER, backup.host, backup.port, ConnectionType.BACKUP), transceivers);
            }
        }
        if (transmitters > 0) {
            config.increaseCounter(new ConnectionInfo(SmppBindType.TRANSMITTER, normalHost, normalPort, ConnectionType.NORMAL), transmitters);
            for (var extra : extraHosts) {
                config.increaseCounter(new ConnectionInfo(SmppBindType.TRANSMITTER, extra.host, extra.port, ConnectionType.EXTRA), transmitters);
            }
            for (var backup : backupHosts) {
                config.increaseCounter(new ConnectionInfo(SmppBindType.TRANSMITTER, backup.host, backup.port, ConnectionType.BACKUP), transmitters);
            }
        }
        if (receivers > 0) {
            config.increaseCounter(new ConnectionInfo(SmppBindType.RECEIVER, normalHost, normalPort, ConnectionType.NORMAL), receivers);
            for (var extra : extraHosts) {
                config.increaseCounter(new ConnectionInfo(SmppBindType.RECEIVER, extra.host, extra.port, ConnectionType.EXTRA), receivers);
            }
            for (var backup : backupHosts) {
                config.increaseCounter(new ConnectionInfo(SmppBindType.RECEIVER, backup.host, backup.port, ConnectionType.BACKUP), receivers);
            }
        }

        return config;
    }

    protected void removeInvalidConnections() {
        for (var handler : sessionHandlers.getAllHandlers()) {
            if (handler.session.isUnbinding() || handler.session.isClosed()) {
                ApplicationLog.write(logger.atDebug(), "removeSmppConnection", ApplicationLog.Status.SUCCESS,
                        field("reason", "sessionClosedOrUnbinding"));
                removeConnection(handler, false);
            }
        }
    }

    protected ConnectionConfiguration getCurrentConnections() {
        ConnectionConfiguration current = new ConnectionConfiguration();
        for (var handler : sessionHandlers.getAllHandlers()) {
            current.increaseCounter(handler.info);
        }
        return current;
    }

    protected void addRemoveConnections(ConnectionConfiguration currentConnections, ConnectionConfiguration configuredConnections) {
        for (var handler : sessionHandlers.getAllHandlers()) {
            if (currentConnections.get(handler.info) > configuredConnections.get(handler.info)) {
                removeConnection(handler, true);
                currentConnections.decreaseCounter(handler.info);
            }
        }

        for (var connectionInfo : configuredConnections.connections.keySet()) {
            int config = configuredConnections.get(connectionInfo);
            int current = currentConnections.get(connectionInfo);

            for (int i = current; i < config; i++) {
                boolean added = addConnection(connectionInfo);
                if (added) {
                    currentConnections.increaseCounter(connectionInfo);
                }
            }
        }
    }

    protected List<ConnectionHost> parseConnectionValue(String connval) {
        if (Strings.isNullOrEmpty(connval)) {
            return Collections.emptyList();
        }

        List<ConnectionHost> result = new ArrayList<>();
        try {
            String[] hosts = connval.split(",");
            for (String hostPort : hosts) {
                String[] hp = hostPort.split(":");
                result.add(new ConnectionHost(hp[0], Integer.parseInt(hp[1])));
            }
        } catch (Exception e) {
            ApplicationLog.write(logger.atWarn(), "parseConnectionHostPort", ApplicationLog.Status.ERROR, field("value", connval));
        }

        return result;
    }

    public final void checkConnections() {
        try {
            removeInvalidConnections();

            var config = getConnectionsConfiguration();
            if (config.hasNoTrasmitters()) {
                long reconnectInterval = configurationProvider.getLongPrpt(_reconnectInterval);
                ApplicationLog.write(logger.atWarn(), "pausingWorker", ApplicationLog.Status.SUCCESS,
                        field("reason", "missingConfiguredTransmitterOrTransceiver"),
                        field("configuredConnections", config), field("reconnectIntervalMs", reconnectInterval));
                initiateAutoSuspension();
                if (!isKeepOnRunning()) {
                    return;
                }
            }

            var current = getCurrentConnections();
            final boolean previousSuspendAuto = suspendAuto;
            if (!suspendAuto && current.hasNoTrasmitters()) {
                suspendAuto = true;
            }

            addRemoveConnections(current, config);

            if (!verifyConnectivity()) {
                if (!previousSuspendAuto) {
                    long reconnectInterval = configurationProvider.getLongPrpt(_reconnectInterval);
                    ApplicationLog.write(logger.atWarn(), "pausingWorker", ApplicationLog.Status.SUCCESS,
                            field("reason", "missingActiveTransmitterOrTransceiver"),
                            field("currentConnections", current), field("reconnectIntervalMs", reconnectInterval));
                    initiateAutoSuspension();
                }
                return;
            }

            if (suspendAuto) {
                ApplicationLog.write(logger.atInfo(), "unpausingWorker", ApplicationLog.Status.SUCCESS,
                        field("reason", "requiredConnectionsEstablished"));
                endAutoSuspension();
            }
        } catch (Exception e) {
            ApplicationLog.write(logger.atWarn().setCause(e), "checkSmppConnections", ApplicationLog.Status.ERROR);
        }
    }

    public void enquireLinks() {
        boolean onlyWhenNoOtherTraffic = configurationProvider.getBlnPrpt(_enquireLinkNoTrafficOnly);
        long prevEnquireRun = System.currentTimeMillis() - configurationProvider.getLongPrpt(_enquireLinkInterval);
        for (SmppClientSessionHandler handler : sessionHandlers.getAllHandlers()) {
            if (Thread.interrupted()) {
                ApplicationLog.write(logger.atDebug(), "sendEnquireLink", ApplicationLog.Status.ERROR, field("reason", "interrupted"));
                return;
            }

            try {
                long handlerLastPduTstamp = handler.getLastPduTimestamp();
                if (handler.session.isBound() &&
                        (handlerLastPduTstamp <= 0 || !onlyWhenNoOtherTraffic || handlerLastPduTstamp < prevEnquireRun)) {
                    handler.session.sendRequestPdu(new EnquireLink(), configurationProvider.getLongPrpt(_requestTout), false);
                }
            } catch (InterruptedException e) {
                ApplicationLog.write(logger.atDebug(), "sendEnquireLink", ApplicationLog.Status.ERROR, field("reason", "interrupted"));
                return;
            } catch (Exception e) {
                ApplicationLog.write(logger.atWarn().setCause(e), "sendEnquireLink", ApplicationLog.Status.ERROR);
            }
        }
    }

    public static Map<Byte, String> parseCodingCharsetString(String csv) {
        Map<Byte, String> map = new HashMap<>();
        if (Strings.isNullOrEmpty(csv)) {
            return map;
        }
        String[] mappings = csv.split(",");
        if (mappings.length == 0) {
            return map;
        }
        for (String mapping : mappings) {
            String[] dcsCharset = mapping.split("_");
            map.put((byte) Integer.parseInt(dcsCharset[0]), CHARSET_HEX.equals(dcsCharset[1]) ? CHARSET_HEX : getCharset(dcsCharset[1], CharsetUtil.NAME_GSM));
        }
        return map;
    }

    public static String getCharset(String name, String def) {
        try {
            String charsetName = name.toUpperCase();
            Charset cs = CharsetUtil.map(charsetName);
            if (cs == null) {
                cs = new CustomCharset(charsetName);
                CharsetUtil.charsets.put(charsetName, cs);
            }
            return charsetName;
        } catch (Exception e) {
            String defUpper = def.toUpperCase();
            ApplicationLog.write(LoggerFactory.getLogger(SmppClientWorker.class).atWarn(), "findCharset", ApplicationLog.Status.ERROR,
                    field("charset", name), field("fallback", defUpper));
            return defUpper;
        }
    }

    public static HashMap<String, String> extractTlvs(Map<Short, String> registeredTlvs, BaseSm request) {
        ArrayList<Tlv> tlvs = request.getOptionalParameters();
        if (tlvs == null || registeredTlvs.isEmpty() || tlvs.isEmpty()) {
            return null;
        }

        HashMap<String, String> extracted = new HashMap<>();
        for (Tlv tlv : tlvs) {
            String tag = registeredTlvs.get(tlv.getTag());
            if (!Strings.isNullOrEmpty(tag)) {
                extracted.put(tag, new String(tlv.getValue(), StandardCharsets.UTF_8));
            }
        }

        return extracted.isEmpty() ? null : extracted;
    }

    @FunctionalInterface
    public interface CoordinatedRetry<M extends StandardMessage> {
        CompletionStage<Void> retry(M message, NackHandlePolicy policy);
    }

    private record CoordinatedResponse<M extends StandardMessage>(CoordinatedSmppSubmission.Part<M> part,
                                                                  CoordinatedRetry<M> retry) {
    }

    public enum MsgIdType {
        StringLiteral,
        SubmitRespHexDlrDec,
        SubmitRespDecDlrHex
    }

    public enum ConnectionType {
        NORMAL, EXTRA, BACKUP
    }

    public enum NackHandlePolicy {
        RETRY_ROUTER, RETRY_WORKER, FAIL
    }

    public record ConnectionHost(String host, int port) {}

    public record ConnectionInfo(SmppBindType bindType, String host, int port, ConnectionType type) {}

    public static class ConnectionConfiguration {
        public final Map<ConnectionInfo, AtomicInteger> connections;

        public ConnectionConfiguration() {
            this.connections = new HashMap<>();
        }

        public int get(ConnectionInfo info) {
            return this.connections.computeIfAbsent(info, k -> new AtomicInteger(0)).get();
        }

        public int increaseCounter(ConnectionInfo info) {
            return increaseCounter(info, 1);
        }

        public int increaseCounter(ConnectionInfo info, int amount) {
            return this.connections.computeIfAbsent(info, k -> new AtomicInteger(0)).addAndGet(amount);
        }

        public int decreaseCounter(ConnectionInfo info) {
            return decreaseCounter(info, 1);
        }

        public int decreaseCounter(ConnectionInfo info, int amount) {
            return this.connections.computeIfAbsent(info, k -> new AtomicInteger(0)).addAndGet(-amount);
        }

        public boolean hasNoTrasmitters() {
            for (var e : connections.entrySet()) {
                if (e.getKey().bindType == SmppBindType.RECEIVER) {
                    continue;
                }
                if (e.getValue().get() > 0) {
                    return false;
                }
            }

            return true;
        }

        @Override
        public String toString() {
            return connections.toString();
        }
    }
}
