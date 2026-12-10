package at.ac.tuwien.ifs.dbrepo.core.exception;

import at.ac.tuwien.ifs.dbrepo.core.api.error.FieldViolation;
import java.util.List;

public class RequestValidationException extends RuntimeException {
    private final List<FieldViolation> errors;

    public RequestValidationException(String field, String reason) {
        this(List.of(new FieldViolation(field, reason)));
    }

    public RequestValidationException(List<FieldViolation> errors) {
        super(errors.getFirst().reason());
        this.errors = List.copyOf(errors);
    }

    public List<FieldViolation> getErrors() {
        return errors;
    }
}
