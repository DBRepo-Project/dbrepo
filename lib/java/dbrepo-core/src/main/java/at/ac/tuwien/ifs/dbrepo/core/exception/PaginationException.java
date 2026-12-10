package at.ac.tuwien.ifs.dbrepo.core.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

@ResponseStatus(code = HttpStatus.BAD_REQUEST, reason = "error.request.pagination")
public class PaginationException extends FieldException {

    public PaginationException(String field, String reason) {
        super(field, reason);
    }


    public PaginationException(String msg) {
        super(msg);
    }

    public PaginationException(String msg, Throwable thr) {
        super(msg + ": " + thr.getLocalizedMessage(), thr);
    }

    public PaginationException(Throwable thr) {
        super(thr);
    }

}
