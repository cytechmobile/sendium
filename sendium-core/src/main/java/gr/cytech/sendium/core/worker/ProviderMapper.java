package gr.cytech.sendium.core.worker;

import gr.cytech.sendium.core.AbstractOutWorker;
import gr.cytech.sendium.core.message.StandardMessage;
import gr.cytech.sendium.util.MessageTrace;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;

/** Records the return information from a routed successful provider submission. */
@Dependent
@WorkerType("providermapper")
public class ProviderMapper extends AbstractOutWorker<StandardMessage> {
    private final ProviderCorrelationMap correlations;

    @Inject
    public ProviderMapper(ProviderCorrelationMap correlations) {
        this.correlations = correlations;
    }

    @Override
    public String getType() {
        return "providermapper";
    }

    @Override
    public StandardMessage doMessage(int threadIndex, StandardMessage message) {
        if (!(message instanceof ProviderSubmitResult result)) {
            logger.warn("providerCorrelation|error|sourceId:{}|reason:unexpectedMessageType", MessageTrace.value(message.serial));
            return null;
        }
        result.correlation().ifPresent(correlation -> correlations.put(result.providerKey(), correlation));
        return null;
    }
}
