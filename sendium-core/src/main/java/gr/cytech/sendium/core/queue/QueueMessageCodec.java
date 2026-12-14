package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.storage.pending.PendingMessageData;
import gr.cytech.sendium.core.worker.ClientDlr;
import gr.cytech.sendium.core.worker.ClientMo;
import gr.cytech.sendium.core.worker.ForwardMoService.ForwardFormat;
import gr.cytech.sendium.core.worker.ForwardWork;
import gr.cytech.sendium.core.worker.ProviderCorrelationMap.Key;
import gr.cytech.sendium.core.worker.RawProviderDlr;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Explicit, versioned JSON format for standalone queue work. */
final class QueueMessageCodec {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    String encode(StandardMessage message) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("schemaVersion", 1);
        switch (message) {
            case RawProviderDlr receipt -> payload.put("providerName", receipt.providerKey().providerName());
            case ClientDlr receipt -> payload.put("providerRejected", receipt.isProviderRejected());
            case ClientMo mo -> {
                payload.put("callbackUrl", mo.callbackUrl());
                payload.put("callbackFormat", mo.callbackFormat().name());
            }
            default -> {
                if (message.getClass() != StandardMessage.class) {
                    throw new IllegalArgumentException("queuePayload|error|reason:unsupportedWorkKind");
                }
            }
        }
        if (message instanceof ForwardWork forward) {
            payload.put("forwardingAttempts", forward.forwardingAttempts());
        }
        payload.put("workKind", message.getClass() == StandardMessage.class ? "sms" : message.routingWorkKind());
        payload.set("message", PendingMessageData.captureQueueFields(message).toNode());
        return MAPPER.writeValueAsString(payload);
    }

    StandardMessage decode(String json) {
        JsonNode payload = MAPPER.readTree(json);
        if (payload.path("schemaVersion").asInt(-1) != 1) {
            throw new IllegalArgumentException("queuePayload|error|reason:unsupportedVersion");
        }
        var data = PendingMessageData.fromNode(payload.path("message"));
        var base = data.restore();
        StandardMessage message = switch (payload.path("workKind").asString()) {
            case "sms" -> base;
            case "raw_provider_dlr" -> new RawProviderDlr(
                    new Key(payload.path("providerName").asString(), base.extrid),
                    base.from, base.to, base.body, base.state, base.errcode, base.tlvs);
            case "client_dlr" -> clientDlr(payload, base);
            case "provider_mo" -> new ClientMo(payload.path("callbackUrl").asString(null),
                    ForwardFormat.valueOf(payload.path("callbackFormat").asString()));
            default -> throw new IllegalArgumentException("queuePayload|error|reason:unsupportedWorkKind");
        };
        if (message instanceof ForwardWork forward) {
            forward.restoreForwardingAttempts(payload.path("forwardingAttempts").asInt(-1));
        }
        return message == base ? base : data.restoreInto(message);
    }

    private static ClientDlr clientDlr(JsonNode payload, StandardMessage base) {
        if (payload.path("providerRejected").asBoolean()) {
            return ClientDlr.providerRejection(base, base.extrid, base.errcode);
        }
        return new ClientDlr(base.serial, base.dlrReturnMetadata, base.extrid, base.state, base.errcode);
    }
}
