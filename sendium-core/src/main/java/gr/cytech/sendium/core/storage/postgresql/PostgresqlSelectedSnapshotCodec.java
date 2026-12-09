package gr.cytech.sendium.core.storage.postgresql;

import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.core.outbound.OutboundWork.SourceId;
import gr.cytech.sendium.core.storage.OutboundStage.Role;
import gr.cytech.sendium.core.storage.OutboundStorageException;
import gr.cytech.sendium.core.storage.pending.PendingMessageData;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.cbor.CBORFactory;
import tools.jackson.dataformat.cbor.CBORMapper;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static gr.cytech.sendium.core.storage.OutboundStage.Role.ROUTER_QUEUE;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNAVAILABLE;
import static gr.cytech.sendium.core.storage.OutboundStorageException.Reason.UNSUPPORTED;

/** Versioned execution snapshot; identity and complete ownership remain relational, not copied here. */
final class PostgresqlSelectedSnapshotCodec {
    private final Role role;

    private final ObjectMapper mapper = CBORMapper.builder(CBORFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(256).build()).build()).build();

    PostgresqlSelectedSnapshotCodec() {
        this(ROUTER_QUEUE);
    }

    PostgresqlSelectedSnapshotCodec(Role role) {
        this.role = role;
    }

    byte[] encode(StandardMessage message, Set<SourceId> sources) {
        validate(message, sources);
        var node = mapper.createObjectNode();
        node.put("schemaVersion", 1);
        try {
            node.set("message", PendingMessageData.capture(message).toNode());
        } catch (OutboundStorageException failure) {
            throw new OutboundStorageException(role, failure.reason(), "executionSnapshot|error|reason:unsupportedPayload", failure);
        }
        try {
            return mapper.writeValueAsBytes(node);
        } catch (JacksonException failure) {
            throw invalid();
        }
    }

    StandardMessage decode(byte[] bytes, Set<SourceId> sources) {
        if (bytes == null || bytes.length == 0) {
            throw invalid();
        }
        try (var parser = mapper.createParser(bytes)) {
            var node = mapper.readTree(parser);
            if (node == null || !node.isObject() || parser.nextToken() != null || node.size() != 2) {
                throw invalid();
            }
            var version = node.required("schemaVersion");
            if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() < 1) {
                throw invalid();
            }
            if (version.intValue() != 1) {
                throw new OutboundStorageException(role, UNSUPPORTED, "executionRecovery|error|reason:unsupportedVersion");
            }
            var message = PendingMessageData.fromNode(node.required("message")).restore();
            validate(message, sources);
            return message;
        } catch (JacksonException | IllegalArgumentException failure) {
            // Parser diagnostics can include body text. Expose only the bounded, payload-free reason.
            throw invalid();
        } catch (OutboundStorageException failure) {
            if (failure.stage() != role) {
                throw new OutboundStorageException(role, failure.reason(), "executionRecovery|error|reason:invalidPayload", failure);
            }
            throw failure;
        }
    }

    private void validate(StandardMessage message, Set<SourceId> sources) {
        try {
            if (message.priority < 1 || message.priority > 3 || message.serial == null ||
                    !sources.contains(new SourceId(UUID.fromString(message.serial)))) {
                throw invalid();
            }
            if (message.reassembledParts != null) {
                var seen = new HashSet<SourceId>();
                for (String original : message.reassembledParts) {
                    var source = new SourceId(UUID.fromString(original));
                    if (!sources.contains(source) || !seen.add(source)) {
                        throw invalid();
                    }
                }
                if (seen.isEmpty() || !message.reassembledParts.getFirst().equals(message.serial)) {
                    throw invalid();
                }
            }
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private OutboundStorageException invalid() {
        return new OutboundStorageException(role, UNAVAILABLE, "executionRecovery|error|reason:invalidSnapshot");
    }
}
