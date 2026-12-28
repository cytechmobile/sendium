package gr.cytech.sendium.util;

import com.cloudhopper.smpp.pdu.SubmitSm;
import com.cloudhopper.smpp.type.Address;
import gr.cytech.sendium.core.message.StandardMessage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static gr.cytech.sendium.util.ApplicationLog.field;
import static org.assertj.core.api.Assertions.assertThat;

class MessageTraceTest {

    @Test
    void suppliesSeparateFieldsWithoutChangingTheTextFormat() {
        StandardMessage message = new StandardMessage();
        message.serial = "gateway|id";
        message.msgId = 42;
        message.acked = true;
        message.body = "SMS body";

        var fields = MessageTrace.fields(message, field("ingress", "http"));

        assertThat(fields).startsWith(field("ingress", "http"), field("serial", "gateway|id"), field("msgId", 42))
                .contains(field("acked", true))
                .noneMatch(field -> "SMS body".equals(field.value()));
        assertThat(ApplicationLog.format("submitMessage", MessageTrace.Status.ACCEPTED, fields))
                .isEqualTo("submitMessage|accepted|ingress:http|" + MessageTrace.identifiers(message))
                .startsWith("submitMessage|accepted|ingress:http|serial:gateway_id|msgId:42|");
    }

    @Test
    void pduFieldsExposeHeaderWithoutAddressesOrContent() {
        SubmitSm submitSm = new SubmitSm();
        submitSm.setSequenceNumber(7);
        submitSm.setSourceAddress(new Address((byte) 1, (byte) 1, "306900000000"));
        submitSm.setDestAddress(new Address((byte) 1, (byte) 1, "306911111111"));

        String text = ApplicationLog.format("receivePdu", ApplicationLog.Status.SUCCESS,
                MessageTrace.pduFields(submitSm, field("sessionId", 1)));

        assertThat(text).isEqualTo("receivePdu|success|sessionId:1|pduCommandId:4|pduSequence:7|pduStatus:0");
        assertThat(ApplicationLog.format("receivePdu", ApplicationLog.Status.SUCCESS, MessageTrace.pduFields(null)))
                .isEqualTo("receivePdu|success|pduCommandId:-|pduSequence:-|pduStatus:-");
    }

    @Test
    void identifiersIncludeSafeSupportContext() {
        StandardMessage message = new StandardMessage();
        message.serial = "gw-1";
        message.msgId = 17;
        message.extrid = "provider-message-1";
        message.type = StandardMessage.MSG_DLR;
        message.priority = StandardMessage.HIGH_PRIORITY;
        message.acked = true;
        message.dcs = StandardMessage.DCS_16BIT;
        message.mclass = 2;
        message.ttl = 60;
        message.ddt = 10;
        message.state = StandardMessage.DLR_STAT_DELIVRD;
        message.errcode = "0";
        message.rtxCnt = 2;
        message.owner_id = "account-1";
        message.systemId = "system-1";
        message.message_center = "smsc-1";
        message.ingateway = "smpp.in";
        message.outgateway = "smpp.out";
        message.nextTarget = "fallback";
        message.onetwork = 20201;
        message.cnetwork = 20205;
        message.smsCnt = 2;
        message.smsSubmitCnt = 3;
        message.reassembledParts = new ArrayList<>(List.of("part-1", "part-2"));
        message.binheader = "UDH-SECRET";
        message.tlvs = new HashMap<>(Map.of("carrier_tag", "TLV-SECRET"));

        String trace = MessageTrace.identifiers(message);

        assertThat(trace).contains(
                "serial:gw-1",
                "|msgId:17",
                "|extrid:provider-message-1",
                "|type:l",
                "|typeId:18",
                "|priority:3",
                "|acked:true",
                "|dcs:8",
                "|mclass:2",
                "|ttl:60",
                "|ddt:10",
                "|state:1",
                "|errcode:0",
                "|rtxCnt:2",
                "|accountId:account-1",
                "|systemId:system-1",
                "|messageCenter:smsc-1",
                "|ingateway:smpp.in",
                "|outgateway:smpp.out",
                "|nextTarget:fallback",
                "|onetwork:20201",
                "|cnetwork:20205",
                "|smsCnt:2",
                "|submitParts:3",
                "|reassembledParts:2",
                "|hasUdh:true",
                "|tlvCount:1");
    }

    @Test
    void identifiersDoNotIncludePayloadAddressesOrArbitraryFields() {
        StandardMessage message = new StandardMessage();
        message.from = "FROM-SECRET";
        message.to = "TO-SECRET";
        message.body = "BODY-SECRET";
        message.binbody = "BINBODY-SECRET";
        message.binheader = "BINHEADER-SECRET";
        message.metadata = "METADATA-SECRET";
        message.field1 = "FIELD-SECRET";
        message.attrs = new HashMap<>(Map.of("attr", "ATTR-SECRET"));
        message.tlvs = new HashMap<>(Map.of("tlv", "TLV-SECRET"));

        String trace = MessageTrace.identifiers(message);

        assertThat(trace).doesNotContain(
                "FROM-SECRET",
                "TO-SECRET",
                "BODY-SECRET",
                "BINBODY-SECRET",
                "BINHEADER-SECRET",
                "METADATA-SECRET",
                "FIELD-SECRET",
                "ATTR-SECRET",
                "TLV-SECRET");
    }

    @Test
    void identifiersUseNamedViberType() {
        StandardMessage message = new StandardMessage();
        message.type = StandardMessage.MSG_VIBER;

        assertThat(MessageTrace.identifiers(message)).contains("|type:v", "|typeId:22");
    }

    @Test
    void identifiersCannotInjectFieldsOrLines() {
        StandardMessage message = new StandardMessage();
        message.serial = "gw|status:forged\r\nnext";
        message.extrid = "provider\tmessage id";

        String trace = MessageTrace.identifiers(message);

        assertThat(trace).startsWith("serial:gw_status:forged__next|msgId:");
        assertThat(trace).contains("|extrid:provider_message_id|");
        assertThat(trace).doesNotContain("\r", "\n", "\t", "|status:");
        assertThat(MessageTrace.value(null)).isEqualTo("-");
        assertThat(MessageTrace.value(" ")).isEqualTo("-");
    }

    @Test
    void missingContextUsesNamedFields() {
        assertThat(MessageTrace.identifiers(null)).isEqualTo("serial:-|msgId:-|extrid:-");
    }

    @Test
    void shouldLogDisablesAllMessageFlowEventsWhenModeIsOff() {
        assertThat(MessageTrace.shouldLog("off", MessageTrace.EVENT_ACCEPTED)).isFalse();
        assertThat(MessageTrace.shouldLog("off", MessageTrace.EVENT_SUBMITTED)).isFalse();
        assertThat(MessageTrace.shouldLog("off", MessageTrace.EVENT_DLR)).isFalse();
        assertThat(MessageTrace.shouldLog("off", MessageTrace.EVENT_DELIVER_SENT)).isFalse();
        assertThat(MessageTrace.shouldLog("off", MessageTrace.EVENT_ROUTED)).isFalse();
    }

    @Test
    void shouldLogAllowsOnlyNecessaryMessageFlowEventsByDefault() {
        assertThat(MessageTrace.shouldLog((String) null, MessageTrace.EVENT_ACCEPTED)).isTrue();
        assertThat(MessageTrace.shouldLog("necessary", MessageTrace.EVENT_SUBMITTED)).isTrue();
        assertThat(MessageTrace.shouldLog(" necessary ", MessageTrace.EVENT_DLR)).isTrue();
        assertThat(MessageTrace.shouldLog("invalid", MessageTrace.EVENT_DELIVER_SENT)).isTrue();
        assertThat(MessageTrace.shouldLog("necessary", MessageTrace.EVENT_ENQUEUED)).isFalse();
        assertThat(MessageTrace.shouldLog("necessary", MessageTrace.EVENT_ROUTED)).isFalse();
        assertThat(MessageTrace.shouldLog("necessary", MessageTrace.EVENT_SUBMIT_RESPONSE)).isFalse();
    }

    @Test
    void shouldLogAllowsEveryMessageFlowEventWhenModeIsAll() {
        assertThat(MessageTrace.shouldLog("all", MessageTrace.EVENT_ACCEPTED)).isTrue();
        assertThat(MessageTrace.shouldLog("all", MessageTrace.EVENT_ENQUEUED)).isTrue();
        assertThat(MessageTrace.shouldLog("all", MessageTrace.EVENT_ROUTED)).isTrue();
        assertThat(MessageTrace.shouldLog("all", MessageTrace.EVENT_SUBMIT_RESPONSE)).isTrue();
    }
}
