package gr.cytech.sendium.util;

import com.cloudhopper.smpp.pdu.Pdu;
import gr.cytech.sendium.conf.SendiumConfigurationProvider;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.util.ApplicationLog.Field;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.function.BiConsumer;

public final class MessageTrace {
    public static final String EVENT_ACCEPTED = "message.accepted";
    public static final String EVENT_DELIVER_SENT = "message.deliver.sent";
    public static final String EVENT_DELIVER_ENQUEUED = "message.deliver.enqueued";
    public static final String EVENT_DELIVER_FAILED = "message.deliver.failed";
    public static final String EVENT_DLR = "message.dlr";
    public static final String EVENT_DROPPED = "message.dropped";
    public static final String EVENT_DELIVERY_FAILED = "message.delivery.failed";
    public static final String EVENT_DELIVERY_RETRY = "message.delivery.retry";
    public static final String EVENT_ENQUEUED = "message.enqueued";
    public static final String EVENT_PROVIDER_LINKED = "message.provider.linked";
    public static final String EVENT_ROUTED = "message.routed";
    public static final String EVENT_ROUTING_MISS = "message.routing.miss";
    public static final String EVENT_SUBMITTED = "message.submitted";
    public static final String EVENT_SUBMIT_RESPONSE = "message.submit.response";
    public static final String[] TRACE_MODE = {"message.trace.mode", TraceMode.NECESSARY.value};

    private MessageTrace() {
    }

    public static String identifiers(StandardMessage msg) {
        StringBuilder text = new StringBuilder();
        forEachField(msg, (name, value) -> ApplicationLog.appendField(text, name, value));
        return text.toString();
    }

    public static Field[] fields(StandardMessage msg, Field... eventFields) {
        var fields = new ArrayList<Field>();
        Collections.addAll(fields, eventFields);
        forEachField(msg, (name, value) -> fields.add(ApplicationLog.field(name, value)));
        return fields.toArray(Field[]::new);
    }

    private static void forEachField(StandardMessage msg, BiConsumer<String, Object> field) {
        if (msg == null) {
            field.accept("serial", null);
            field.accept("msgId", null);
            field.accept("extrid", null);
            return;
        }

        field.accept("serial", msg.serial);
        field.accept("msgId", msg.msgId);
        field.accept("extrid", msg.extrid);
        field.accept("type", StandardMessage.getType(msg.type));
        field.accept("typeId", msg.type);
        field.accept("priority", msg.priority);
        field.accept("acked", msg.acked);
        field.accept("dcs", msg.dcs);
        field.accept("mclass", msg.mclass);
        field.accept("ttl", msg.ttl);
        field.accept("ddt", msg.ddt);
        field.accept("state", msg.state);
        field.accept("errcode", msg.errcode);
        field.accept("rtxCnt", msg.rtxCnt);
        field.accept("accountId", msg.owner_id);
        field.accept("systemId", msg.systemId);
        field.accept("messageCenter", msg.message_center);
        field.accept("ingateway", msg.ingateway);
        field.accept("outgateway", msg.outgateway);
        field.accept("nextTarget", msg.nextTarget);
        field.accept("onetwork", msg.onetwork);
        field.accept("cnetwork", msg.cnetwork);
        field.accept("smsCnt", msg.smsCnt);
        field.accept("submitParts", msg.smsSubmitCnt);
        field.accept("reassembledParts", size(msg.reassembledParts));
        field.accept("hasUdh", hasValue(msg.binheader));
        field.accept("tlvCount", size(msg.tlvs));
    }

    public static String pdu(Pdu pdu) {
        if (pdu == null) {
            return "pduCommandId=- pduSequence=- pduStatus=-";
        }

        return "pduCommandId=" + pdu.getCommandId() +
                " pduSequence=" + pdu.getSequenceNumber() +
                " pduStatus=" + pdu.getCommandStatus();
    }

    public static Field[] pduFields(Pdu pdu, Field... eventFields) {
        var fields = new ArrayList<Field>();
        Collections.addAll(fields, eventFields);
        fields.add(ApplicationLog.field("pduCommandId", pdu == null ? null : pdu.getCommandId()));
        fields.add(ApplicationLog.field("pduSequence", pdu == null ? null : pdu.getSequenceNumber()));
        fields.add(ApplicationLog.field("pduStatus", pdu == null ? null : pdu.getCommandStatus()));
        return fields.toArray(Field[]::new);
    }

    public static String value(String value) {
        return ApplicationLog.sanitizeValue(value);
    }

    public static boolean shouldLog(SendiumConfigurationProvider configurationProvider, String eventName) {
        String mode = configurationProvider == null ? TRACE_MODE[1] : configurationProvider.getPrpt(TRACE_MODE);
        return shouldLog(mode, eventName);
    }

    public static boolean shouldLog(String mode, String eventName) {
        return TraceMode.from(mode).allows(eventName);
    }

    private static boolean hasValue(String value) {
        return value != null && !value.isBlank();
    }

    private static int size(Collection<?> values) {
        return values == null ? 0 : values.size();
    }

    private static int size(Map<?, ?> values) {
        return values == null ? 0 : values.size();
    }

    public enum Status implements ApplicationLog.Outcome {
        ACCEPTED("accepted"),
        ENQUEUED("enqueued"),
        SUBMITTED("submitted"),
        PROCESSED("processed"),
        SENT("sent"),
        REJECTED("rejected"),
        BLOCKED("blocked"),
        DROPPED("dropped"),
        UNRESOLVED("unresolved"),
        RETRY("retry");

        private final String token;

        Status(String token) {
            this.token = token;
        }

        @Override
        public String token() {
            return token;
        }
    }

    private enum TraceMode {
        OFF("off"),
        NECESSARY("necessary"),
        ALL("all");

        private final String value;

        TraceMode(String value) {
            this.value = value;
        }

        private static TraceMode from(String value) {
            String normalized = value == null ? "" : value.trim();
            if (OFF.value.equalsIgnoreCase(normalized)) {
                return OFF;
            } else if (ALL.value.equalsIgnoreCase(normalized)) {
                return ALL;
            } else {
                return NECESSARY;
            }
        }

        private boolean allows(String eventName) {
            return switch (this) {
                case OFF -> false;
                case NECESSARY -> isNecessaryEvent(eventName);
                case ALL -> true;
            };
        }

        private boolean isNecessaryEvent(String eventName) {
            return switch (eventName) {
                case EVENT_ACCEPTED, EVENT_SUBMITTED, EVENT_DLR, EVENT_DELIVER_SENT -> true;
                default -> false;
            };
        }
    }
}
