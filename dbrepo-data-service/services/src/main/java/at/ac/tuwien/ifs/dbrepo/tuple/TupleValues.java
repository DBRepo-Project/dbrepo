package at.ac.tuwien.ifs.dbrepo.tuple;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Column;
import at.ac.tuwien.ifs.dbrepo.core.exception.TupleMalformedException;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Types;
import java.util.Base64;
import java.util.Locale;

/** Parses one JSON value against the type of its column. Pure: no I/O. */
final class TupleValues {

    /* DECIMAL has at most 65 digits; larger numbers are refused before they are expanded */
    private static final int MAX_DIGITS = 65;

    private TupleValues() {
    }

    static TupleParameter parse(Column column, Object value) throws TupleMalformedException {
        if (value == null) {
            return new TupleParameter.Null(nullType(column));
        }
        return switch (column.getColumnType()) {
            case BLOB, TINYBLOB, MEDIUMBLOB, LONGBLOB -> new TupleParameter.Upload(uploadKey(column, value));
            case TEXT, CHAR, VARCHAR, TINYTEXT, MEDIUMTEXT, LONGTEXT, ENUM, SET, DATE, DATETIME, TIMESTAMP, TIME,
                 YEAR -> new TupleParameter.Text(text(column, value));
            case BIGINT, SERIAL, INT, MEDIUMINT, SMALLINT, TINYINT -> new TupleParameter.Whole(whole(column, value));
            case DECIMAL -> new TupleParameter.Decimal(decimal(column, value));
            case FLOAT, DOUBLE -> new TupleParameter.Real(real(column, value));
            case BOOL -> new TupleParameter.Bool(bool(column, value));
            case BINARY, VARBINARY -> new TupleParameter.Bytes(bytes(column, value));
            case BIT -> isSingleBit(column)
                    ? new TupleParameter.Bool(bool(column, value))
                    : new TupleParameter.Whole(bits(column, value));
        };
    }

    private static int nullType(Column column) {
        return switch (column.getColumnType()) {
            case BLOB, TINYBLOB, MEDIUMBLOB, LONGBLOB -> Types.BLOB;
            case TEXT, CHAR, VARCHAR, TINYTEXT, MEDIUMTEXT, LONGTEXT, ENUM, SET -> Types.VARCHAR;
            case DATE -> Types.DATE;
            case DATETIME, TIMESTAMP -> Types.TIMESTAMP;
            case TIME, YEAR -> Types.TIME;
            case BIGINT, SERIAL -> Types.BIGINT;
            case INT, MEDIUMINT -> Types.INTEGER;
            case SMALLINT -> Types.SMALLINT;
            case TINYINT -> Types.TINYINT;
            case DECIMAL -> Types.DECIMAL;
            case FLOAT -> Types.FLOAT;
            case DOUBLE -> Types.DOUBLE;
            case BOOL -> Types.BOOLEAN;
            case BINARY -> Types.BINARY;
            case VARBINARY -> Types.VARBINARY;
            case BIT -> Types.BIT;
        };
    }

    private static boolean isSingleBit(Column column) {
        return column.getSize() == null || column.getSize() <= 1;
    }

    private static String uploadKey(Column column, Object value) throws TupleMalformedException {
        if (value instanceof String key) {
            return key;
        }
        throw invalid(column, "an upload key");
    }

    private static String text(Column column, Object value) throws TupleMalformedException {
        if (value instanceof CharSequence || value instanceof Number || value instanceof Boolean) {
            return value.toString();
        }
        throw invalid(column, "a text value");
    }

    /** Any JSON number or numeric text, exactly; null when it is not a finite number. */
    private static BigDecimal number(Object value) {
        return switch (value) {
            case BigDecimal decimal -> decimal;
            case BigInteger integer -> new BigDecimal(integer);
            case Long n -> BigDecimal.valueOf(n);
            case Integer n -> BigDecimal.valueOf(n);
            case Short n -> BigDecimal.valueOf(n);
            case Byte n -> BigDecimal.valueOf(n);
            /* shortest decimal that reads back as this double/float, as the writer most likely typed it */
            case Double n -> Double.isFinite(n) ? new BigDecimal(n.toString()) : null;
            case Float n -> Float.isFinite(n) ? new BigDecimal(n.toString()) : null;
            case String text -> {
                try {
                    yield new BigDecimal(text.trim());
                } catch (NumberFormatException e) {
                    yield null;
                }
            }
            default -> null;
        };
    }

    private static boolean tooLarge(BigDecimal number) {
        return (long) number.precision() - number.scale() > MAX_DIGITS;
    }

    private static BigInteger whole(Column column, Object value) throws TupleMalformedException {
        final BigDecimal number = number(value);
        if (number == null || tooLarge(number)) {
            throw invalid(column, "an integer");
        }
        try {
            return number.toBigIntegerExact();
        } catch (ArithmeticException e) {
            throw invalid(column, "an integer");
        }
    }

    private static BigInteger bits(Column column, Object value) throws TupleMalformedException {
        final BigInteger bits = whole(column, value);
        if (bits.signum() < 0) {
            throw invalid(column, "a non-negative integer");
        }
        return bits;
    }

    private static BigDecimal decimal(Column column, Object value) throws TupleMalformedException {
        final BigDecimal number = number(value);
        if (number == null || tooLarge(number)) {
            throw invalid(column, "a decimal number");
        }
        final BigDecimal stripped = number.stripTrailingZeros();
        /* without precision and scale in the metadata, the database decides */
        final long scale = column.getD() == null ? 0 : column.getD();
        if ((column.getSize() != null || column.getD() != null) && stripped.scale() > scale) {
            throw new TupleMalformedException("Column " + column.getInternalName() + " allows at most " + scale
                    + " fraction digits");
        }
        /* MariaDB's JDBC driver expands BigDecimal with toPlainString(); bound scale even without metadata or for 0e-N */
        if (stripped.scale() > MAX_DIGITS) {
            throw invalid(column, "a decimal number");
        }
        return number.scale() > MAX_DIGITS ? stripped : number;
    }

    private static double real(Column column, Object value) throws TupleMalformedException {
        final BigDecimal number = number(value);
        /* BigDecimal.doubleValue stays cheap for huge exponents and gives infinity for them */
        final double real = number == null ? Double.NaN : number.doubleValue();
        if (!Double.isFinite(real)) {
            throw invalid(column, "a finite number");
        }
        return real;
    }

    private static boolean bool(Column column, Object value) throws TupleMalformedException {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof String text) {
            switch (text.trim().toLowerCase(Locale.ROOT)) {
                case "true", "1" -> { return true; }
                case "false", "0" -> { return false; }
                default -> { /* fall through */ }
            }
        } else if (value instanceof Number) {
            final BigDecimal number = number(value);
            if (number != null) {
                if (number.compareTo(BigDecimal.ONE) == 0) {
                    return true;
                }
                if (number.signum() == 0) {
                    return false;
                }
            }
        }
        throw invalid(column, "true, false, 1 or 0");
    }

    private static byte[] bytes(Column column, Object value) throws TupleMalformedException {
        if (value instanceof String text) {
            try {
                return Base64.getDecoder().decode(text.trim());
            } catch (IllegalArgumentException e) {
                /* fall through */
            }
        }
        throw invalid(column, "base64 text");
    }

    private static TupleMalformedException invalid(Column column, String expected) {
        return new TupleMalformedException("Column " + column.getInternalName() + " expects " + expected);
    }

}
