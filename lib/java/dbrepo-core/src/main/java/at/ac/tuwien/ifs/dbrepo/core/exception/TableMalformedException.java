package at.ac.tuwien.ifs.dbrepo.core.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

@ResponseStatus(code = HttpStatus.BAD_REQUEST, reason = "error.table.invalid")
public class TableMalformedException extends FieldException {

    public TableMalformedException(String field, String reason) {
        super(field, reason);
    }


    public TableMalformedException(String message) {
        super(message);
    }

    public TableMalformedException(String message, Throwable thr) {
        super(message, thr);
    }

    public TableMalformedException(Throwable thr) {
        super(thr);
    }

}
