package at.ac.tuwien.ifs.dbrepo.core.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

/** A tuple does not fit the current columns of its table: unknown column, unparseable value or missing keys. */
@ResponseStatus(code = HttpStatus.BAD_REQUEST, reason = "error.tuple.invalid")
public class TupleMalformedException extends Exception {

    public TupleMalformedException(String message) {
        super(message);
    }

    public TupleMalformedException(String message, Throwable thr) {
        super(message, thr);
    }

}
