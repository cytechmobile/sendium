package gr.cytech.sendium.core.dlr;

import gr.cytech.sendium.core.message.DlrReturnMetadata.HttpCallbackFormat;
import gr.cytech.sendium.util.ApplicationLog;
import gr.cytech.sendium.util.MessageTrace;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.arc.properties.IfBuildProperty;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

import static gr.cytech.sendium.util.ApplicationLog.field;

@ApplicationScoped
@IfBuildProperty(name = "sendium.dlr.persistence.enabled", stringValue = "true", enableIfMissing = false)
public class ForwardDlrService {
    private static final Logger logger = LoggerFactory.getLogger(ForwardDlrService.class);
    private static final ObjectMapper CALLBACK_JSON = new JsonMapper();

    private static final int DUE_BATCH_SIZE = 500;
    private static final int MAX_IN_FLIGHT_PER_HOST = 10;
    private static final int MAX_ATTEMPTS = 10;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    private static final int DLR_DELIVERED = 1;
    private static final int DLR_FAILED = 2;
    private static final int DLR_BUFFERED = 4;
    private static final int DLR_SMSC_SUBMIT = 8;

    @Inject
    @ConfigProperty(name = "sendium.dlr.http.retry-interval", defaultValue = "1H")
    Duration retryInterval = Duration.ofHours(1);

    private final DlrService dlrService;
    private final HttpClient httpClient;
    private Counter successfulReturns;
    private Counter failedReturns;

    @Inject
    public ForwardDlrService(DlrService dlrService) {
        this(dlrService, dlrService.isProcessingDisabled() ? null : newHttpClient());
    }

    ForwardDlrService(DlrService dlrService, HttpClient httpClient) {
        this.dlrService = dlrService;
        this.httpClient = httpClient;
    }

    @PostConstruct
    void initialize() {
        if (dlrService.isProcessingDisabled()) {
            return;
        }
        try {
            if (retryInterval == null || retryInterval.isNegative() || retryInterval.toMillis() < 1) {
                throw new IllegalArgumentException("dlrCallbackConfig|error|setting:sendium.dlr.http.retry-interval" +
                        "|reason:nonPositiveMillisecondInterval");
            }
            Math.addExact(System.currentTimeMillis(), retryInterval.toMillis());
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("dlrCallbackConfig|error|setting:sendium.dlr.http.retry-interval" +
                    "|reason:intervalOverflow", overflow);
        }
    }

    /** CDI binds automatically; direct construction can opt in without changing callback behavior. */
    @Inject
    public void bindMetrics(MeterRegistry metrics) {
        if (dlrService.isProcessingDisabled()) {
            return;
        }
        successfulReturns = metrics.counter("sendium.dlr.return.attempts", "channel", "http", "result", "success");
        failedReturns = metrics.counter("sendium.dlr.return.attempts", "channel", "http", "result", "failure");
    }

    private void recordReturn(boolean success) {
        if (successfulReturns != null) {
            (success ? successfulReturns : failedReturns).increment();
        }
    }

    public static HttpClient newHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(REQUEST_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Scheduled(every = "1s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void dispatchDueDeliveries() {
        if (dlrService.isProcessingDisabled()) {
            return;
        }
        List<MessageState> dueDeliveries;
        try {
            dueDeliveries = dlrService.claimDueHttpDeliveries(DUE_BATCH_SIZE);
        } catch (RuntimeException e) {
            ApplicationLog.write(logger.atError(), "claimDlrCallbacks", ApplicationLog.Status.ERROR);
            return;
        }

        Map<String, Semaphore> hostLimits = new ConcurrentHashMap<>();
        try (var senders = Executors.newVirtualThreadPerTaskExecutor()) {
            for (MessageState state : dueDeliveries) {
                senders.submit(() -> dispatchSafely(state, hostLimits));
            }
        }
    }

    private void dispatchSafely(MessageState state, Map<String, Semaphore> hostLimits) {
        try {
            dispatch(state, hostLimits);
        } catch (RuntimeException e) {
            ApplicationLog.write(logger.atError(), "dlrCallback", ApplicationLog.Status.ERROR,
                    field("gatewayMsgId", state.getGatewayMsgId()), field("reason", "unexpected_dispatch_failure"));
        }
    }

    private void dispatch(MessageState dueState, Map<String, Semaphore> hostLimits) {
        String gatewayMsgId = dueState.getGatewayMsgId();
        // WHY: Submission rejection is Kannel bit 16, not a failed handset receipt (bit 2).
        int eventType = "provider_rejected".equals(dueState.getLastDeliveryResult()) ?
                16 : mapToKannelType(dueState.getStatus());
        if (dueState.getHttpCallbackFormat() == HttpCallbackFormat.KANNEL_GET && (dueState.getDlrMask() & eventType) == 0) {
            completeDelivery(gatewayMsgId, dueState.getDeliveryAttemptCount());
            return;
        }
        HttpRequest request;
        try {
            request = buildRequest(dueState);
        } catch (RuntimeException e) {
            failInvalidDelivery(gatewayMsgId, dueState.getDeliveryAttemptCount());
            return;
        }

        int attempt = dueState.getDeliveryAttemptCount();
        Semaphore hostLimit = hostLimits.computeIfAbsent(
                request.uri().getHost().toLowerCase(Locale.ROOT), ignored -> new Semaphore(MAX_IN_FLIGHT_PER_HOST));
        boolean acquired = false;
        boolean attempted = false;
        try {
            hostLimit.acquire();
            acquired = true;
            attempted = true;
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                recordReturn(true);
                completeDelivery(gatewayMsgId, attempt);
            } else {
                recordReturn(false);
                handleAttemptFailure(gatewayMsgId, attempt, "http_failure");
            }
        } catch (HttpTimeoutException e) {
            recordReturn(false);
            handleAttemptFailure(gatewayMsgId, attempt, "timeout");
        } catch (InterruptedException e) {
            if (attempted) {
                recordReturn(false);
            }
            handleAttemptFailure(gatewayMsgId, attempt, "interrupted");
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            if (attempted) {
                recordReturn(false);
            }
            handleAttemptFailure(gatewayMsgId, attempt, "transport_failure");
        } finally {
            if (acquired) {
                hostLimit.release();
            }
        }
    }

    static HttpRequest buildRequest(MessageState state) {
        return buildRequest(state, mapToKannelType(state.getStatus()));
    }

    public static HttpRequest buildRequest(MessageState state, int eventType) {
        String callbackTemplate = state.getForwardDlrUrl();
        if (callbackTemplate == null || callbackTemplate.isBlank()) {
            throw new IllegalArgumentException("Missing callback URI");
        }
        boolean jsonPost = state.getHttpCallbackFormat() == HttpCallbackFormat.JSON_POST;
        String forwardUrl = jsonPost ? callbackTemplate : buildForwardUrl(
                callbackTemplate, state.getGatewayMsgId(), state.getProviderMessageId(), eventType);
        URI uri = URI.create(forwardUrl);
        String scheme = uri.getScheme();
        String normalizedScheme = scheme == null ? "" : scheme.toLowerCase(Locale.ROOT);
        if (uri.getHost() == null || !(normalizedScheme.equals("http") || normalizedScheme.equals("https"))) {
            throw new IllegalArgumentException("Callback URI must use HTTP or HTTPS");
        }
        var request = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(REQUEST_TIMEOUT);
        if (jsonPost) {
            String status = switch (state.getStatus()) {
                case DELIVERED -> "delivered";
                case FAILED -> "failed";
                default -> throw new IllegalArgumentException("Native callback requires a terminal outcome");
            };
            var payload = CALLBACK_JSON.createObjectNode()
                    .put("messageId", state.getGatewayMsgId())
                    .put("status", status)
                    .put("errorCode", state.getErrorCode());
            return request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .build();
        }
        return request.GET().build();
    }

    private void completeDelivery(String gatewayMsgId, int attempt) {
        try {
            if (!dlrService.completeDelivery(gatewayMsgId, attempt)) {
                recordStorageError(gatewayMsgId, attempt, "complete");
            }
        } catch (RuntimeException e) {
            recordStorageError(gatewayMsgId, attempt, "complete");
        }
    }

    private void handleAttemptFailure(String gatewayMsgId, int attempt, String result) {
        ApplicationLog.write(logger.atWarn(), "dlrCallback",
                attempt < MAX_ATTEMPTS ? MessageTrace.Status.RETRY : ApplicationLog.Status.ERROR,
                field("gatewayMsgId", gatewayMsgId), field("attempt", attempt), field("reason", result));
        try {
            boolean updated;
            if (attempt < MAX_ATTEMPTS) {
                updated = dlrService.retryDelivery(
                        gatewayMsgId, attempt, result, Math.addExact(System.currentTimeMillis(), retryInterval.toMillis()));
            } else {
                updated = dlrService.failDelivery(gatewayMsgId, attempt, result);
            }
            if (!updated) {
                recordStorageError(gatewayMsgId, attempt, "finish");
            }
        } catch (RuntimeException e) {
            recordStorageError(gatewayMsgId, attempt, "finish");
        }
    }

    private void failInvalidDelivery(String gatewayMsgId, int attempt) {
        ApplicationLog.write(logger.atWarn(), "dlrCallback", ApplicationLog.Status.ERROR,
                field("gatewayMsgId", gatewayMsgId), field("reason", "invalid_uri"));
        try {
            if (!dlrService.failInvalidDelivery(gatewayMsgId, attempt, "invalid_uri")) {
                recordStorageError(gatewayMsgId, attempt, "invalid");
            }
        } catch (RuntimeException e) {
            recordStorageError(gatewayMsgId, attempt, "invalid");
        }
    }

    private void recordStorageError(String gatewayMsgId, int attempt, String operation) {
        ApplicationLog.write(logger.atError(), "updateDlrCallback", ApplicationLog.Status.ERROR,
                field("gatewayMsgId", gatewayMsgId), field("attempt", attempt), field("action", operation));
    }

    public static int mapToKannelType(MessageState.MessageStatus status) {
        if (status == null) {
            return DLR_BUFFERED;
        }
        return switch (status) {
            case ACCEPTED -> DLR_BUFFERED;
            case SENT -> DLR_SMSC_SUBMIT;
            case DELIVERED -> DLR_DELIVERED;
            case FAILED -> DLR_FAILED;
        };
    }

    static String buildForwardUrl(String template, String gatewayId, String providerId, int kannelType) {
        StringBuilder result = new StringBuilder(template.length());
        for (int index = 0; index < template.length(); index++) {
            char current = template.charAt(index);
            if (current != '%' || index + 1 == template.length()) {
                result.append(current);
                continue;
            }
            char token = template.charAt(++index);
            switch (token) {
                case 'I' -> result.append(urlEncode(gatewayId));
                case 'F' -> result.append(urlEncode(providerId));
                case 'd' -> result.append(kannelType);
                case '%' -> result.append('%');
                default -> result.append('%').append(token);
            }
        }
        return result.toString();
    }

    private static String urlEncode(String value) {
        return value == null ? "" : URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
