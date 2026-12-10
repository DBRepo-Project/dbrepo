package at.ac.tuwien.ifs.dbrepo.core.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

@ResponseStatus(code = HttpStatus.BAD_REQUEST, reason = "error.request.sort")
public class SortException extends FieldException {

    public SortException(String field, String reason) {
        super(field, reason);
    }


    public SortException(String msg) {
        super(msg);
    }

    public SortException(String msg, Throwable thr) {
        super(msg + ": " + thr.getLocalizedMessage(), thr);
    }

    public SortException(Throwable thr) {
        super(thr);
    }

}
