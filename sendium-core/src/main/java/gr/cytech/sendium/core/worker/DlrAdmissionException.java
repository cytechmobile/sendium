package gr.cytech.sendium.core.worker;

public class DlrAdmissionException extends DlrStorageException {
    private final Reason reason;

    DlrAdmissionException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }

    public enum Reason { CAPACITY_EXCEEDED, UNSUPPORTED }
}
