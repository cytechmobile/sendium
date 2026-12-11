package gr.cytech.sendium.core.worker;

import java.util.UUID;

/** A provider MO with its configured HTTP callback. */
public final class ClientMo extends ForwardWork {
    final String callbackUrl;
    final ForwardMoService.ForwardFormat callbackFormat;

    public ClientMo(String callbackUrl, ForwardMoService.ForwardFormat format) {
        serial = UUID.randomUUID().toString();
        this.callbackUrl = callbackUrl;
        callbackFormat = format;
    }

    @Override
    public String routingWorkKind() {
        return "provider_mo";
    }
}
