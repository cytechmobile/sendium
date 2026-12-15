package gr.cytech.sendium.core.smpp.server;

import gr.cytech.sendium.core.message.StandardMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** Builds one message from received SMPP parts in their existing ordinal order. */
final class MultipartMessageAssembly {
    private MultipartMessageAssembly() {
    }

    static <M extends StandardMessage> M assemble(List<M> parts) {
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("Assembly requires received parts");
        }
        M message = parts.getFirst();
        String body = parts.stream().map(part -> part.body).collect(Collectors.joining(""));
        var sourceIds = parts.stream().map(part -> part.serial).collect(Collectors.toCollection(ArrayList::new));
        message.binheader = null;
        message.body = body;
        message.reassembledParts = sourceIds;
        return message;
    }
}
