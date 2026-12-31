package gr.cytech.sendium.app.outbound;

import gr.cytech.sendium.core.smpp.client.SmppClientWorker;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap;
import gr.cytech.sendium.routing.OutgoingWorkerManager;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

record OutboundDelivery(String sourceId, ProviderCorrelationMap.Key key) {
    static OutboundDelivery submitAndSendReceipt(HttpClient client, URI sendsms, URI provider,
                                                OutgoingWorkerManager workers, ProviderCorrelationMap correlations) throws Exception {
        assertThat(get(client, provider.resolve("/ready")).statusCode()).isEqualTo(200);
        String callback = URLEncoder.encode(provider.resolve("/dlr") + "?id=%I&provider=%F&status=%d",
                StandardCharsets.UTF_8);
        var response = get(client, URI.create(sendsms +
                "?username=test&password=secret&from=Sender&to=306900000001&text=memory-sms&dlr-mask=3&dlr-url=" + callback));
        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(get(client, provider.resolve("/submitted")).body()).isEqualTo("memory-sms");

        var worker = workers.getWorkersCopy().stream().filter(SmppClientWorker.class::isInstance)
                .map(SmppClientWorker.class::cast).findFirst().orElseThrow();
        var key = new ProviderCorrelationMap.Key(worker.getDlrProviderName(), "memory-sms-id");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (correlations.find(key).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(correlations.find(key)).hasValueSatisfying(value -> assertThat(value.sourceId()).isEqualTo(response.body()));
        assertThat(get(client, provider.resolve("/send-dlr")).statusCode()).isEqualTo(200);
        return new OutboundDelivery(response.body(), key);
    }

    void verifyReceipt(HttpClient client, URI provider) throws Exception {
        assertThat(get(client, provider.resolve("/observed-dlr")).body())
                .isEqualTo("id=" + sourceId + "&provider=memory-sms-id&status=1");
    }

    static HttpResponse<String> get(HttpClient client, URI uri) throws Exception {
        return client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
