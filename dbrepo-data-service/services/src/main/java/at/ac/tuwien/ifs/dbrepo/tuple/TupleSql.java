package at.ac.tuwien.ifs.dbrepo.tuple;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Column;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.exception.TableMalformedException;
import at.ac.tuwien.ifs.dbrepo.core.exception.TupleMalformedException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds the SQL text and parameters of a tuple write from the current columns of its table. Pure: no I/O, so the
 * whole tuple is checked before a connection or an Upload stream opens. The first problem found is reported.
 */
final class TupleSql {

    private TupleSql() {
    }

    static TupleStatement.Insert insert(Database database, Table table, Map<String, Object> data)
            throws TableMalformedException, TupleMalformedException {
        requireColumns(table);
        final List<TupleParameter> parameters = new ArrayList<>();
        final StringBuilder names = new StringBuilder();
        final StringBuilder placeholders = new StringBuilder();
        for (Map.Entry<String, Object> entry : entries(data)) {
            final Column column = column(table, entry.getKey());
            parameters.add(TupleValues.parse(column, entry.getValue()));
            names.append(names.isEmpty() ? "" : ", ").append(identifier(column.getInternalName()));
            placeholders.append(placeholders.isEmpty() ? "" : ", ").append("?");
        }
        final String sql = "INSERT INTO " + target(database, table) + " (" + names + ") VALUES (" + placeholders
                + ");";
        return new TupleStatement.Insert(database, table, sql, parameters);
    }

    static TupleStatement.Update update(Database database, Table table, Map<String, Object> data,
                                        Map<String, Object> keys)
            throws TableMalformedException, TupleMalformedException {
        requireColumns(table);
        if (data == null || data.isEmpty()) {
            throw new TupleMalformedException("An update needs at least one column to change");
        }
        requireKeys(keys, "An update");
        final List<TupleParameter> parameters = new ArrayList<>();
        final StringBuilder assignments = new StringBuilder();
        for (Map.Entry<String, Object> entry : entries(data)) {
            final Column column = column(table, entry.getKey());
            parameters.add(TupleValues.parse(column, entry.getValue()));
            assignments.append(assignments.isEmpty() ? "" : ", ").append(identifier(column.getInternalName())).append(" = ?");
        }
        final String sql = "UPDATE " + target(database, table) + " SET " + assignments + " WHERE "
                + where(table, keys, parameters) + ";";
        return new TupleStatement.Update(database, table, sql, parameters);
    }

    static TupleStatement.Delete delete(Database database, Table table, Map<String, Object> keys)
            throws TableMalformedException, TupleMalformedException {
        requireColumns(table);
        requireKeys(keys, "A delete");
        final List<TupleParameter> parameters = new ArrayList<>();
        final String sql = "DELETE FROM " + target(database, table) + " WHERE " + where(table, keys, parameters) + ";";
        return new TupleStatement.Delete(database, table, sql, parameters);
    }

    /** Keys select the tuples; a key whose value is null matches with IS NULL and has no parameter. */
    private static String where(Table table, Map<String, Object> keys, List<TupleParameter> parameters)
            throws TupleMalformedException {
        final StringBuilder where = new StringBuilder();
        for (Map.Entry<String, Object> entry : entries(keys)) {
            final Column column = column(table, entry.getKey());
            where.append(where.isEmpty() ? "" : " AND ").append(identifier(column.getInternalName()));
            if (entry.getValue() == null) {
                where.append(" IS NULL");
            } else {
                parameters.add(TupleValues.parse(column, entry.getValue()));
                where.append(" = ?");
            }
        }
        return where.toString();
    }

    private static Set<Map.Entry<String, Object>> entries(Map<String, Object> values) {
        return values == null ? Set.of() : values.entrySet();
    }

    private static void requireColumns(Table table) throws TableMalformedException {
        if (table.getColumns() == null || table.getColumns().isEmpty()) {
            throw new TableMalformedException("Columns are not known");
        }
    }

    private static void requireKeys(Map<String, Object> keys, String write) throws TupleMalformedException {
        if (keys == null || keys.isEmpty()) {
            throw new TupleMalformedException(write + " needs at least one key");
        }
    }

    private static Column column(Table table, String name) throws TupleMalformedException {
        for (Column column : table.getColumns()) {
            if (column.getInternalName().equals(name)) {
                return column;
            }
        }
        throw new TupleMalformedException("Tuple names an unknown column");
    }

    private static String target(Database database, Table table) {
        return identifier(database.getInternalName()) + "." + identifier(table.getInternalName());
    }

    private static String identifier(String name) {
        return "`" + name.replace("`", "``") + "`";
    }

}
