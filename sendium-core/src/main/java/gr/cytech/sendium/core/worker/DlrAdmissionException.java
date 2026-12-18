package gr.cytech.sendium.core.worker;

/** Rejection by the managed DLR capacity or admission policy. */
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
