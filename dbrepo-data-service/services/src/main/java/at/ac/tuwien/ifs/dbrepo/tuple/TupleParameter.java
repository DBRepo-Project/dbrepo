package at.ac.tuwien.ifs.dbrepo.tuple;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Base64;

/** One parsed value of a tuple, in the order of the placeholders of its statement. */
public sealed interface TupleParameter {

    /** SQL NULL of the given {@link java.sql.Types} type. */
    record Null(int sqlType) implements TupleParameter {
    }

    /** Text, enum, set, date and time values; the database parses them. */
    record Text(String value) implements TupleParameter {
    }

    /** Integer and BIT(n) values, exact. */
    record Whole(BigInteger value) implements TupleParameter {
    }

    /** DECIMAL values, exact. */
    record Decimal(BigDecimal value) implements TupleParameter {
    }

    /** FLOAT and DOUBLE values. */
    record Real(double value) implements TupleParameter {
    }

    /** BOOL and BIT(1) values. */
    record Bool(boolean value) implements TupleParameter {
    }

    /** BINARY and VARBINARY values, decoded from base64. */
    record Bytes(byte[] value) implements TupleParameter {

        public Bytes {
            value = value.clone();
        }

        @Override
        public byte[] value() {
            return value.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Bytes bytes && Arrays.equals(value, bytes.value);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(value);
        }

        @Override
        public String toString() {
            return "Bytes[" + Base64.getEncoder().encodeToString(value) + "]";
        }
    }

    /** A BLOB value: the key of an Upload, streamed from the Storage Service when bound. */
    record Upload(String key) implements TupleParameter {
    }

}
