package at.ac.tuwien.ifs.dbrepo.core.exception;

/** Checked domain exceptions can carry a request field when the caller can correct the error. */
public abstract class FieldException extends Exception {
    private final String field;

    protected FieldException(String field, String reason) {
        super(reason);
        this.field = field;
    }

    protected FieldException(String message, Throwable cause) {
        super(message, cause);
        this.field = null;
    }

    protected FieldException(String message) {
        super(message);
        this.field = null;
    }

    protected FieldException(Throwable cause) {
        super(cause);
        this.field = null;
    }

    public String getField() {
        return field;
    }
}
