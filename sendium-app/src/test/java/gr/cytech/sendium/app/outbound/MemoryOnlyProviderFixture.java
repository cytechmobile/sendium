package gr.cytech.sendium.app.outbound;

import com.cloudhopper.smpp.SmppConstants;
import com.cloudhopper.smpp.SmppServerConfiguration;
import com.cloudhopper.smpp.SmppServerHandler;
import com.cloudhopper.smpp.SmppServerSession;
import com.cloudhopper.smpp.SmppSessionConfiguration;
import com.cloudhopper.smpp.impl.DefaultSmppServer;
import com.cloudhopper.smpp.impl.DefaultSmppSessionHandler;
import com.cloudhopper.smpp.pdu.BaseBind;
import com.cloudhopper.smpp.pdu.BaseBindResp;
import com.cloudhopper.smpp.pdu.DeliverSm;
import com.cloudhopper.smpp.pdu.PduRequest;
import com.cloudhopper.smpp.pdu.PduResponse;
import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.pdu.SubmitSmResp;
import com.cloudhopper.smpp.type.Address;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

final class MemoryOnlyProviderFixture {
    private final CompletableFuture<SmppServerSession> boundSession = new CompletableFuture<>();
    private final LinkedBlockingQueue<String> submits = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<String> dlrs = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<String> mos = new LinkedBlockingQueue<>();
    private DefaultSmppServer smpp;
    private HttpServer http;
    private java.util.concurrent.ExecutorService httpExecutor;
    private Path config;

    Map<String, String> start() {
        try {
            startHttp();
            int smppPort = startSmpp();
            String callback = "http://127.0.0.1:" + http.getAddress().getPort();
            config = Files.createTempDirectory("sendium-memory-flow-");
            Files.writeString(config.resolve("credentials.yml"), """
                    credentials:
                      - type: HTTP
                        accountId: test
                        systemId: test
                        password: secret
                    """);
            Files.writeString(config.resolve("routingTable.conf"), """
                    [default]
                    correlate:workKind:equals:raw_provider_dlr
                    dlrforward:workKind:equals:client_dlr
                    moforward:workKind:equals:provider_mo
                    provider::default:
                    """);
            Files.writeString(config.resolve("smsg.properties"), """
                    outSms.instance.provider.enable=true
                    outSms.instance.provider.type=smppclient
                    outSms.instance.provider.username=upstream-user
                    outSms.instance.provider.password=upstream-secret
                    outSms.instance.provider.host=127.0.0.1
                    outSms.instance.provider.port=%d
                    outSms.instance.provider.connections.transceivers=1
                    outSms.instance.provider.forward.mo.url=%s/mo
                    outSms.instance.provider.forward.mo.format=JSON
                    outSms.instance.correlate.enable=true
                    outSms.instance.correlate.type=dlrcorrelator
                    outSms.instance.dlrforward.enable=true
                    outSms.instance.dlrforward.type=forward
                    outSms.instance.moforward.enable=true
                    outSms.instance.moforward.type=forward
                    """.formatted(smppPort, callback));
            return Map.of("smsg.credentials.file.path", config.resolve("credentials.yml").toString(),
                    "smsg.properties.file.path", config.resolve("smsg.properties").toString(),
                    "smsg.routing.file.path", config.resolve("routingTable.conf").toString(),
                    "test.memory-provider.url", callback);
        } catch (Exception failure) {
            stop();
            throw new IllegalStateException("Could not start the memory-only provider fixture", failure);
        }
    }

    private int startSmpp() throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        var configuration = new SmppServerConfiguration();
        configuration.setHost("127.0.0.1");
        configuration.setPort(port);
        smpp = new DefaultSmppServer(configuration, new SmppServerHandler() {
            @Override
            public void sessionBindRequested(Long id, SmppSessionConfiguration session, BaseBind request) {
                session.setName("memory-provider");
            }

            @Override
            public void sessionCreated(Long id, SmppServerSession session, BaseBindResp response) {
                session.serverReady(new DefaultSmppSessionHandler() {
                    @Override
                    public PduResponse firePduRequestReceived(PduRequest request) {
                        if (request instanceof SubmitSm submit) {
                            submits.offer(new String(submit.getShortMessage(), StandardCharsets.US_ASCII));
                            SubmitSmResp accepted = submit.createResponse();
                            accepted.setMessageId("memory-sms-id");
                            return accepted;
                        }
                        return request.createResponse();
                    }
                });
                boundSession.complete(session);
            }

            @Override
            public void sessionDestroyed(Long id, SmppServerSession session) {
            }
        });
        smpp.start();
        return port;
    }

    private void startHttp() throws IOException {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpExecutor = Executors.newVirtualThreadPerTaskExecutor();
        http.setExecutor(httpExecutor);
        http.createContext("/ready", exchange -> service(exchange, () -> {
            boundSession.get(10, TimeUnit.SECONDS);
            return "bound";
        }));
        http.createContext("/submitted", exchange -> service(exchange, () -> submits.poll(10, TimeUnit.SECONDS)));
        http.createContext("/send-dlr", exchange -> service(exchange, () -> send(true)));
        http.createContext("/send-mo", exchange -> service(exchange, () -> send(false)));
        http.createContext("/observed-dlr", exchange -> service(exchange, () -> dlrs.poll(10, TimeUnit.SECONDS)));
        http.createContext("/observed-mo", exchange -> service(exchange, () -> mos.poll(10, TimeUnit.SECONDS)));
        http.createContext("/unexpected-callback", exchange -> service(exchange, () -> {
            String extraDlr = dlrs.poll(300, TimeUnit.MILLISECONDS);
            return extraDlr == null ? mos.poll(300, TimeUnit.MILLISECONDS) : extraDlr;
        }));
        http.createContext("/dlr", exchange -> service(exchange, () -> {
            dlrs.offer(exchange.getRequestURI().getQuery());
            return "received";
        }));
        http.createContext("/mo", exchange -> service(exchange, () -> {
            mos.offer(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            return "received";
        }));
        http.start();
    }

    private String send(boolean receipt) throws Exception {
        var deliver = new DeliverSm();
        deliver.setSourceAddress(new Address((byte) 1, (byte) 1, "306900000001"));
        deliver.setDestAddress(new Address((byte) 1, (byte) 1, "Sender"));
        deliver.setDataCoding(SmppConstants.DATA_CODING_DEFAULT);
        if (receipt) {
            deliver.setEsmClass(SmppConstants.ESM_CLASS_MT_SMSC_DELIVERY_RECEIPT);
        }
        String text = receipt
                ? "id:memory-sms-id sub:001 dlvrd:001 submit date:2612101200 done date:2612101201 stat:DELIVRD err:000 text:e2e"
                : "memory-mo";
        deliver.setShortMessage(text.getBytes(StandardCharsets.US_ASCII));
        var future = boundSession.get(10, TimeUnit.SECONDS).sendRequestPdu(deliver, 5_000, true);
        if (!future.await(5_000) || !future.isSuccess() || future.getResponse().getCommandStatus() != SmppConstants.STATUS_OK) {
            throw new IllegalStateException("Sendium did not accept the provider " + (receipt ? "DLR" : "MO"));
        }
        return "accepted";
    }

    private void service(HttpExchange exchange, Probe operation) throws IOException {
        try (exchange) {
            String body;
            int status;
            try {
                body = operation.run();
                status = body == null ? 204 : 200;
            } catch (Exception failure) {
                body = failure.toString();
                status = 500;
            }
            byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    void stop() {
        if (http != null) {
            http.stop(0);
        }
        if (httpExecutor != null) {
            httpExecutor.close();
        }
        if (smpp != null) {
            smpp.destroy(0, 100);
        }
        if (config != null) {
            try {
                Files.deleteIfExists(config.resolve("credentials.yml"));
                Files.deleteIfExists(config.resolve("routingTable.conf"));
                Files.deleteIfExists(config.resolve("smsg.properties"));
                Files.deleteIfExists(config);
            } catch (IOException failure) {
                throw new IllegalStateException("Could not remove the memory-only fixture configuration", failure);
            }
        }
    }

    @FunctionalInterface
    interface Probe {
        String run() throws Exception;
    }
}
