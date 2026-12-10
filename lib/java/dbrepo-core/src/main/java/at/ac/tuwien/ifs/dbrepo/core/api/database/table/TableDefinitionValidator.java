package at.ac.tuwien.ifs.dbrepo.core.api.database.table;

import at.ac.tuwien.ifs.dbrepo.core.api.database.table.columns.ColumnTypeDto;
import at.ac.tuwien.ifs.dbrepo.core.api.error.FieldViolation;
import at.ac.tuwien.ifs.dbrepo.core.mapper.DatabaseNames;
import java.util.HashSet;
import java.util.List;

public final class TableDefinitionValidator {
    public static final List<ColumnTypeDto> NEED_NOTHING = List.of(ColumnTypeDto.BOOL, ColumnTypeDto.SERIAL);
    public static final List<ColumnTypeDto> NEED_SIZE = List.of(ColumnTypeDto.VARCHAR, ColumnTypeDto.BINARY, ColumnTypeDto.VARBINARY);
    public static final List<ColumnTypeDto> CAN_HAVE_SIZE = List.of(ColumnTypeDto.CHAR, ColumnTypeDto.VARCHAR, ColumnTypeDto.BINARY, ColumnTypeDto.VARBINARY, ColumnTypeDto.BIT, ColumnTypeDto.TINYINT, ColumnTypeDto.SMALLINT, ColumnTypeDto.MEDIUMINT, ColumnTypeDto.INT);
    public static final List<ColumnTypeDto> CAN_HAVE_SIZE_AND_D = List.of(ColumnTypeDto.DOUBLE, ColumnTypeDto.DECIMAL);

    private TableDefinitionValidator() {}

    public static FieldViolation columnViolation(CreateTableDto data) {
        if (data == null) return new FieldViolation("body", "a table definition is required");
        if (data.getColumns() == null) return new FieldViolation("columns", "is required");
        var names = new HashSet<String>();
        boolean serial = false;
        for (int i = 0; i < data.getColumns().size(); i++) {
            var column = data.getColumns().get(i);
            String path = "columns[" + i + "].";
            if (column == null) return new FieldViolation("columns[" + i + "]", "must be an object");
            var type = column.getType();
            if (type == null) return new FieldViolation(path + "type", "is required");
            if (!names.add(DatabaseNames.internalName(column.getName()))) return new FieldViolation(path + "name", "must be unique after conversion to a database column name");
            Long size = column.getSize(), d = column.getD();
            if (NEED_SIZE.contains(type) && size == null)
                return new FieldViolation(path + "size", "is required for " + type);
            if ((CAN_HAVE_SIZE.contains(type) || CAN_HAVE_SIZE_AND_D.contains(type)) && size != null && size < 0)
                return new FieldViolation(path + "size", "must be zero or greater");
            if (CAN_HAVE_SIZE_AND_D.contains(type)) {
                if ((d == null) != (size == null))
                    return new FieldViolation(path + (size == null ? "size" : "d"), "supply both size and d, or omit both");
                long maxSize = type == ColumnTypeDto.DECIMAL ? 65 : 255;
                long maxD = type == ColumnTypeDto.DECIMAL ? 38 : 30;
                if (size != null && (size < 1 || size > maxSize))
                    return new FieldViolation(path + "size", "must be between 1 and " + maxSize);
                if (d != null && (d < 0 || d > maxD || d > size))
                    return new FieldViolation(path + "d", "must be between 0 and " + Math.min(maxD, size));
            }
            if (type == ColumnTypeDto.ENUM && (column.getEnums() == null || column.getEnums().isEmpty()))
                return new FieldViolation(path + "enums", "at least one allowed value is required");
            if (type == ColumnTypeDto.SET && (column.getSets() == null || column.getSets().isEmpty()))
                return new FieldViolation(path + "sets", "at least one allowed value is required");
            if (type == ColumnTypeDto.SERIAL) {
                if (serial) return new FieldViolation(path + "type", "only one serial column is allowed");
                if (Boolean.TRUE.equals(column.getNullAllowed())) return new FieldViolation(path + "null_allowed", "must be false for a serial column");
                serial = true;
            }
        }
        return null;
    }
}
