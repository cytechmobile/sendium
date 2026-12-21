package gr.cytech.sendium.core.queue;

import gr.cytech.sendium.core.message.DlrReturnMetadata;
import gr.cytech.sendium.core.message.StandardMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class QueueMessageMappingTest {
    private final QueueMessageCodec codec = new QueueMessageCodec();

    static Stream<Field> messageFields() {
        return Stream.of(StandardMessage.class.getFields()).filter(field -> !Modifier.isStatic(field.getModifiers()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("messageFields")
    void roundTripsEveryPreservedField(Field field) throws Exception {
        StandardMessage message = message();
        Object sample = sample(field);
        field.set(message, sample);
        assertThat(field.get(roundTrip(message))).usingRecursiveComparison().isEqualTo(sample);
    }

    @Test
    void capturedDataIsDetachedFromMutableInputsAndRestoredMessages() {
        StandardMessage message = message();
        var list = new ArrayList<>(List.of("first", "second"));
        message.attrs = new HashMap<>(Map.of("items", list));
        message.tlvs = new HashMap<>(Map.of("0427", "1"));
        message.reassembledParts = new ArrayList<>(List.of("source-a"));
        String encoded = codec.encode(message);
        list.clear();
        message.tlvs.clear();
        message.reassembledParts.clear();

        StandardMessage restored = codec.decode(encoded);
        assertThat(restored.attrs.get("items")).isEqualTo(List.of("first", "second"));
        restored.attrs.clear();
        restored.tlvs.clear();
        restored.reassembledParts.clear();
        var decodedAgain = codec.decode(encoded);
        assertThat(decodedAgain.attrs).containsKey("items");
        assertThat(decodedAgain.tlvs).containsEntry("0427", "1");
        assertThat(decodedAgain.reassembledParts).containsExactly("source-a");
    }

    @Test
    void preservesExplicitReceiptMasks() {
        for (int mask : new int[]{0, 1, 2, 3}) {
            StandardMessage message = message();
            message.dlrReturnMetadata = DlrReturnMetadata.http("account", "sender", "recipient",
                    "https://example.test/dlr", mask);
            StandardMessage restored = roundTrip(message);
            assertThat(restored.dlrReturnMetadata).isEqualTo(message.dlrReturnMetadata);
        }
    }

    @Test
    void preservesNullCollectionsAndBothDlrChannels() {
        for (var metadata : List.of(DlrReturnMetadata.http("account", "sender", "recipient", "https://example.test/dlr"),
                DlrReturnMetadata.httpJson("account", "sender", "recipient", "https://example.test/callback"),
                DlrReturnMetadata.smpp("account", "system", "sender", "recipient"))) {
            StandardMessage message = message();
            message.dlrReturnMetadata = metadata;
            StandardMessage restored = roundTrip(message);
            assertThat(restored.dlrReturnMetadata).isEqualTo(metadata);
            assertThat(restored.attrs).isNull();
            assertThat(restored.tlvs).isNull();
            assertThat(restored.reassembledParts).isNull();
        }
    }

    static StandardMessage message() {
        StandardMessage message = new StandardMessage();
        message.serial = "6634ad89-7b7e-4b94-9328-3b982d3e0898";
        message.from = "sender";
        message.to = "recipient";
        message.body = "private body";
        return message;
    }

    private StandardMessage roundTrip(StandardMessage message) {
        return codec.decode(codec.encode(message));
    }

    private static Object sample(Field field) {
        return switch (field.getName()) {
            case "serial" -> message().serial;
            case "attrs" -> new HashMap<>(Map.of("routing-input", List.of("value", 7L)));
            case "tlvs" -> new HashMap<>(Map.of("0427", "1"));
            case "reassembledParts" -> new ArrayList<>(List.of("original-a", "original-b"));
            case "dlrReturnMetadata" -> DlrReturnMetadata.http("account", "sender", "recipient", "https://example.test/dlr");
            case "marginStatus" -> StandardMessage.MarginStatus.KNOWN;
            default -> {
                Class<?> type = field.getType();
                if (type == String.class) {
                    yield "value-for-" + field.getName();
                }
                if (type == int.class) {
                    yield 37;
                }
                if (type == long.class) {
                    yield 9_000_000_001L;
                }
                if (type == byte.class) {
                    yield (byte) -7;
                }
                if (type == boolean.class) {
                    yield true;
                }
                if (type == double.class) {
                    yield 1.25d;
                }
                if (type == Object.class) {
                    yield new ArrayList<>(List.of("extension", (short) 4, true));
                }
                throw new AssertionError("Unmapped field: " + field.getName());
            }
        };
    }
}
