package at.ac.tuwien.ifs.dbrepo.tuple;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.exception.StorageNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.exception.StorageUnavailableException;
import at.ac.tuwien.ifs.dbrepo.service.BlobParameters;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

/**
 * A tuple write that passed validation against the columns of its table, with its SQL text and parameters. Only
 * {@link TupleStatements} creates one.
 */
public sealed abstract class TupleStatement permits TupleStatement.Insert, TupleStatement.Update,
        TupleStatement.Delete {

    private final Database database;
    private final Table table;
    private final String sql;
    private final List<TupleParameter> parameters;

    private TupleStatement(Database database, Table table, String sql, List<TupleParameter> parameters) {
        this.database = database;
        this.table = table;
        this.sql = sql;
        this.parameters = List.copyOf(parameters);
    }

    public Database database() {
        return database;
    }

    public Table table() {
        return table;
    }

    /** Parameterized SQL; one placeholder per parameter, in order. */
    public String sql() {
        return sql;
    }

    public List<TupleParameter> parameters() {
        return parameters;
    }

    /**
     * Binds every parameter to a statement prepared from {@link #sql()}. Upload streams are opened through
     * {@code blobs}, which must stay open until the statement has run.
     *
     * @throws StorageNotFoundException    An Upload was removed after validation.
     * @throws StorageUnavailableException The Storage Service cannot be reached.
     */
    public void bind(PreparedStatement statement, BlobParameters blobs) throws SQLException,
            StorageNotFoundException, StorageUnavailableException {
        int index = 1;
        for (TupleParameter parameter : parameters) {
            switch (parameter) {
                case TupleParameter.Null value -> statement.setNull(index, value.sqlType());
                case TupleParameter.Text value -> statement.setString(index, value.value());
                case TupleParameter.Whole value -> {
                    if (value.value().bitLength() < Long.SIZE) {
                        statement.setLong(index, value.value().longValue());
                    } else {
                        statement.setBigDecimal(index, new BigDecimal(value.value()));
                    }
                }
                case TupleParameter.Decimal value -> statement.setBigDecimal(index, value.value());
                case TupleParameter.Real value -> statement.setDouble(index, value.value());
                case TupleParameter.Bool value -> statement.setBoolean(index, value.value());
                case TupleParameter.Bytes value -> statement.setBytes(index, value.value());
                case TupleParameter.Upload value -> statement.setBinaryStream(index, blobs.open(value.key()));
            }
            index++;
        }
    }

    public static final class Insert extends TupleStatement {
        Insert(Database database, Table table, String sql, List<TupleParameter> parameters) {
            super(database, table, sql, parameters);
        }
    }

    public static final class Update extends TupleStatement {
        Update(Database database, Table table, String sql, List<TupleParameter> parameters) {
            super(database, table, sql, parameters);
        }
    }

    public static final class Delete extends TupleStatement {
        Delete(Database database, Table table, String sql, List<TupleParameter> parameters) {
            super(database, table, sql, parameters);
        }
    }

}
