package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/** Explicit representation of the base fields shared by all queue work kinds. */
final class QueueMessageData {
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private final ObjectNode fields;

    private QueueMessageData(ObjectNode fields) {
        this.fields = fields;
    }

    /** Captures only the base fields; the caller must encode the subtype separately. */
    static ObjectNode encode(StandardMessage message) {
        if (!Double.isFinite(message.marginPercentage)) {
            throw QueuePayloadFields.unsupported();
        }
        ObjectNode data = NODES.objectNode();
        data.put("from", message.from);
        data.put("to", message.to);
        data.put("timestamp", message.timestamp);
        data.put("type", message.type);
        data.put("body", message.body);
        data.put("serial", message.serial);
        data.put("messageCenter", message.message_center);
        data.put("ownerId", message.owner_id);
        data.put("systemId", message.systemId);
        data.put("priority", message.priority);
        data.put("acked", message.acked);
        data.put("msgId", message.msgId);
        data.put("expr", message.expr);
        data.put("rtxCnt", message.rtxCnt);
        data.put("binbody", message.binbody);
        data.put("binheader", message.binheader);
        data.put("flash", message.flash);
        data.put("mclass", message.mclass);
        data.put("ttl", message.ttl);
        data.put("ddt", message.ddt);
        data.put("dcs", message.dcs);
        data.put("onetwork", message.onetwork);
        data.put("cnetwork", message.cnetwork);
        data.put("ingateway", message.ingateway);
        data.put("outgateway", message.outgateway);
        data.put("state", message.state);
        data.put("cost", message.cost);
        data.put("ctstamp", message.ctstamp);
        data.put("sutstamp", message.sutstamp);
        data.put("errcode", message.errcode);
        data.put("extrid", message.extrid);
        data.put("nextTarget", message.nextTarget);
        data.set("field1", QueueExtensionValues.encode(message.field1));
        data.set("field2", QueueExtensionValues.encode(message.field2));
        data.set("field3", QueueExtensionValues.encode(message.field3));
        data.set("field4", QueueExtensionValues.encode(message.field4));
        data.set("field5", QueueExtensionValues.encode(message.field5));
        data.set("field6", QueueExtensionValues.encode(message.field6));
        data.set("field7", QueueExtensionValues.encode(message.field7));
        data.set("field8", QueueExtensionValues.encode(message.field8));
        data.set("field9", QueueExtensionValues.encode(message.field9));
        data.set("field10", QueueExtensionValues.encode(message.field10));
        data.put("paid", message.paid);
        data.put("metadata", message.metadata);
        data.put("smsCnt", message.smsCnt);
        data.put("smsSubmitCnt", message.smsSubmitCnt);
        data.set("attrs", QueueExtensionValues.encode(message.attrs));
        data.set("reassembledParts", strings(message.reassembledParts));
        data.set("dlrReturnMetadata", dlr(message.dlrReturnMetadata));
        data.set("tlvs", tlvs(message.tlvs));
        data.put("dispatchType", message.dispatchType);
        data.put("hlrRoute", message.hlrRoute);
        data.put("marginPercentage", message.marginPercentage);
        data.put("marginStatus", message.marginStatus == null ? null : message.marginStatus.name());
        return data;
    }

    StandardMessage restore() {
        return restoreInto(new StandardMessage());
    }

    /** Restores the base fields into a new message of the caller's known subtype. */
    <M extends StandardMessage> M restoreInto(M message) {
        message.from = text("from");
        message.to = text("to");
        message.timestamp = text("timestamp");
        message.type = integer("type");
        message.body = text("body");
        message.serial = text("serial");
        message.message_center = text("messageCenter");
        message.owner_id = text("ownerId");
        message.systemId = text("systemId");
        message.priority = integer("priority");
        message.acked = bool("acked");
        message.msgId = integer("msgId");
        message.expr = longValue("expr");
        message.rtxCnt = integer("rtxCnt");
        message.binbody = text("binbody");
        message.binheader = text("binheader");
        message.flash = bool("flash");
        message.mclass = integer("mclass");
        message.ttl = integer("ttl");
        message.ddt = integer("ddt");
        message.dcs = (byte) QueuePayloadFields.integer(field("dcs"), Byte.MIN_VALUE, Byte.MAX_VALUE);
        message.onetwork = integer("onetwork");
        message.cnetwork = integer("cnetwork");
        message.ingateway = text("ingateway");
        message.outgateway = text("outgateway");
        message.state = integer("state");
        message.cost = longValue("cost");
        message.ctstamp = longValue("ctstamp");
        message.sutstamp = longValue("sutstamp");
        message.errcode = text("errcode");
        message.extrid = text("extrid");
        message.nextTarget = text("nextTarget");
        message.field1 = QueueExtensionValues.decode(field("field1"));
        message.field2 = QueueExtensionValues.decode(field("field2"));
        message.field3 = QueueExtensionValues.decode(field("field3"));
        message.field4 = QueueExtensionValues.decode(field("field4"));
        message.field5 = QueueExtensionValues.decode(field("field5"));
        message.field6 = QueueExtensionValues.decode(field("field6"));
        message.field7 = QueueExtensionValues.decode(field("field7"));
        message.field8 = QueueExtensionValues.decode(field("field8"));
        message.field9 = QueueExtensionValues.decode(field("field9"));
        message.field10 = QueueExtensionValues.decode(field("field10"));
        message.paid = bool("paid");
        message.metadata = text("metadata");
        message.smsCnt = integer("smsCnt");
        message.smsSubmitCnt = integer("smsSubmitCnt");
        message.attrs = attributes(field("attrs"));
        message.reassembledParts = readStrings(field("reassembledParts"));
        message.dlrReturnMetadata = readDlr(field("dlrReturnMetadata"));
        message.tlvs = readTlvs(field("tlvs"));
        message.dispatchType = integer("dispatchType");
        message.hlrRoute = text("hlrRoute");
        message.marginPercentage = QueuePayloadFields.decimal(field("marginPercentage"));
        String status = text("marginStatus");
        try {
            message.marginStatus = status == null ? null : StandardMessage.MarginStatus.valueOf(status);
        } catch (IllegalArgumentException failure) {
            throw QueuePayloadFields.corrupt();
        }
        return message;
    }

    static QueueMessageData fromNode(JsonNode node) {
        if (!(node instanceof ObjectNode object)) {
            throw QueuePayloadFields.corrupt();
        }
        return new QueueMessageData(object);
    }

    private JsonNode field(String name) {
        return QueuePayloadFields.required(fields, name);
    }

    private String text(String name) {
        return QueuePayloadFields.text(field(name));
    }

    private int integer(String name) {
        return QueuePayloadFields.integer(field(name), Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    private long longValue(String name) {
        return QueuePayloadFields.integer(field(name));
    }

    private boolean bool(String name) {
        return QueuePayloadFields.bool(field(name));
    }

    private static JsonNode strings(ArrayList<String> values) {
        if (values == null) {
            return NODES.nullNode();
        }
        var result = NODES.arrayNode();
        values.forEach(result::add);
        return result;
    }

    private static ArrayList<String> readStrings(JsonNode node) {
        if (node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw QueuePayloadFields.corrupt();
        }
        var result = new ArrayList<String>();
        node.forEach(value -> result.add(QueuePayloadFields.text(value)));
        return result;
    }

    private static JsonNode tlvs(HashMap<String, String> values) {
        if (values == null) {
            return NODES.nullNode();
        }
        var result = NODES.objectNode();
        try {
            new TreeMap<>(values).forEach(result::put);
        } catch (ClassCastException | NullPointerException failure) {
            throw QueuePayloadFields.unsupported();
        }
        return result;
    }

    private static HashMap<String, String> readTlvs(JsonNode node) {
        if (node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw QueuePayloadFields.corrupt();
        }
        var result = new HashMap<String, String>();
        node.properties().forEach(entry -> result.put(entry.getKey(), QueuePayloadFields.text(entry.getValue())));
        return result;
    }

    private static Map<String, Object> attributes(JsonNode node) {
        Object value = QueueExtensionValues.decode(node);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw QueuePayloadFields.corrupt();
        }
        var result = new HashMap<String, Object>();
        map.forEach((key, item) -> result.put((String) key, item));
        return result;
    }

    private static JsonNode dlr(DlrReturnMetadata metadata) {
        if (metadata == null) {
            return NODES.nullNode();
        }
        if (metadata.channel() == null) {
            throw QueuePayloadFields.unsupported();
        }
        var result = NODES.objectNode();
        result.put("channel", metadata.channel().name());
        result.put("accountId", metadata.accountId());
        result.put("systemId", metadata.systemId());
        result.put("sourceAddress", metadata.sourceAddress());
        result.put("destinationAddress", metadata.destinationAddress());
        result.put("forwardDlrUrl", metadata.forwardDlrUrl());
        result.put("dlrMask", metadata.dlrMask());
        result.put("httpCallbackFormat", metadata.httpCallbackFormat().name());
        return result;
    }

    private static DlrReturnMetadata readDlr(JsonNode node) {
        if (node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw QueuePayloadFields.corrupt();
        }
        try {
            var channel = DlrReturnMetadata.DeliveryChannel.valueOf(
                    QueuePayloadFields.nonNullText(QueuePayloadFields.required(node, "channel")));
            return new DlrReturnMetadata(channel,
                    QueuePayloadFields.text(QueuePayloadFields.required(node, "accountId")),
                    QueuePayloadFields.text(QueuePayloadFields.required(node, "systemId")),
                    QueuePayloadFields.text(QueuePayloadFields.required(node, "sourceAddress")),
                    QueuePayloadFields.text(QueuePayloadFields.required(node, "destinationAddress")),
                    QueuePayloadFields.text(QueuePayloadFields.required(node, "forwardDlrUrl")),
                    QueuePayloadFields.integer(QueuePayloadFields.required(node, "dlrMask"), 0, 3),
                    DlrReturnMetadata.HttpCallbackFormat.valueOf(
                            QueuePayloadFields.nonNullText(QueuePayloadFields.required(node, "httpCallbackFormat"))));
        } catch (IllegalArgumentException failure) {
            throw QueuePayloadFields.corrupt();
        }
    }
}
