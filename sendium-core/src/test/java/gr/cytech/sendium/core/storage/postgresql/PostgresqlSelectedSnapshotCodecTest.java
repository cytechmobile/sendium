package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStage;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import org.junit.jupiter.api.Test;
import tools.jackson.dataformat.cbor.CBORMapper;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNSUPPORTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlSelectedSnapshotCodecTest {
    private final PostgresqlSelectedSnapshotCodec codec = new PostgresqlSelectedSnapshotCodec();
    private final SourceId source = new SourceId(UUID.randomUUID());

    @Test
    void snapshotCopiesTheExplicitPayloadWithoutCopyingRelationalOwnership() {
        var message = message();
        message.field1 = new byte[]{1, 2};
        byte[] bytes = codec.encode(message, Set.of(source));
        message.body = "late mutation";
        ((byte[]) message.field1)[0] = 9;
        var decoded = codec.decode(bytes, Set.of(source));
        assertThat(decoded.body).isEqualTo("committed");
        assertThat((byte[]) decoded.field1).containsExactly((byte) 1, (byte) 2);
        var node = CBORMapper.builder().build().readTree(bytes);
        assertThat(node.size()).isEqualTo(2);
        assertThat(node.has("sources")).isFalse();
    }

    @Test
    void rejectsUnknownVersionAndTrailingContentWithoutPayloadDiagnostics() {
        var mapper = CBORMapper.builder().build();
        var node = mapper.createObjectNode();
        node.put("schemaVersion", 2);
        node.putObject("message").put("body", "private-body");
        assertReason(() -> codec.decode(mapper.writeValueAsBytes(node), Set.of(source)), UNSUPPORTED);
        byte[] valid = codec.encode(message(), Set.of(source));
        byte[] trailing = Arrays.copyOf(valid, valid.length + 1);
        trailing[trailing.length - 1] = 1;
        assertReason(() -> codec.decode(trailing, Set.of(source)), UNAVAILABLE);
        assertReason(() -> codec.decode(new byte[]{0}, Set.of(source)), UNAVAILABLE);
    }

    @Test
    void validatesRepresentativeOriginalsAndPayloadTypes() {
        byte[] valid = codec.encode(message(), Set.of(source));
        assertReason(() -> codec.decode(valid, Set.of(new SourceId(UUID.randomUUID()))), UNAVAILABLE);
        var invalidOriginals = message();
        invalidOriginals.reassembledParts = new ArrayList<>(List.of(source.value().toString(), source.value().toString()));
        assertReason(() -> codec.encode(invalidOriginals, Set.of(source)), UNAVAILABLE);
        var unsupported = message();
        unsupported.field1 = new Object();
        assertReason(() -> codec.encode(unsupported, Set.of(source)), UNSUPPORTED);
    }

    private StandardMessage message() {
        var message = new StandardMessage();
        message.serial = source.value().toString();
        message.body = "committed";
        return message;
    }

    private static void assertReason(Runnable action, OutboundStorageException.Reason reason) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(OutboundStorageException.class, failure -> {
            assertThat(failure.reason()).isEqualTo(reason);
            assertThat(failure.stage()).isEqualTo(OutboundStage.Role.ROUTER_QUEUE);
            assertThat(failure.getMessage()).doesNotContain("private-body");
        });
    }
}
