package at.ac.tuwien.ifs.dbrepo.service.impl;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Column;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.ColumnType;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.exception.RequestValidationException;
import at.ac.tuwien.ifs.dbrepo.mapper.MariaDbMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TupleValidationTest {
    private final MariaDbMapper mapper = mock(MariaDbMapper.class, CALLS_REAL_METHODS);
    private final PreparedStatement statement = mock(PreparedStatement.class);

    @ParameterizedTest
    @CsvSource({"data.value,INT,not-numeric", "data.active,BOOL,maybe", "keys.id,BIGINT,1.5",
                "data.weight,DOUBLE,Infinity", "data.price,DECIMAL,not-numeric"})
    void invalidValueNamesItsField(String field, ColumnType type, String value) {
        var error = assertThrows(RequestValidationException.class,
                () -> mapper.prepareStatementWithColumnTypeObject(null, statement, type, 1, field, value));
        assertEquals(field, error.getErrors().getFirst().field());
        assertFalse(error.getErrors().getFirst().reason().isBlank());
        assertFalse(error.getMessage().contains(value));
        verifyNoInteractions(statement);
    }

    @ParameterizedTest
    @ValueSource(strings = {"data", "keys"})
    void unknownColumnNamesItsMap(String field) {
        var table = Table.builder().columns(List.of(Column.builder().internalName("sensor").build())).build();
        var error = assertThrows(RequestValidationException.class,
                () -> TableServiceMariaDbImpl.validateColumns(table, Map.of("unknown", 1), field));
        assertEquals(field + ".unknown", error.getErrors().getFirst().field());
    }

    @Test
    void validBooleanValuesRemainDistinct() throws Exception {
        mapper.prepareStatementWithColumnTypeObject(null, statement, ColumnType.BOOL, 1, "data.active", "1");
        mapper.prepareStatementWithColumnTypeObject(null, statement, ColumnType.BOOL, 2, "data.active", false);
        verify(statement).setBoolean(1, true);
        verify(statement).setBoolean(2, false);
    }
    @Test
    void csvChecksHeaderNamesAndPreservesFileOrder() throws Exception {
        var columns = List.of("id", "air_temperature");
        assertArrayEquals(new String[]{"air_temperature", "id"},
                DataServiceSparkImpl.csvColumns(columns, new String[]{"Air Temperature", "ID"}, true));
        assertArrayEquals(columns.toArray(), DataServiceSparkImpl.csvColumns(columns, new String[]{"_c0", "_c1"}, false));
        var error = assertThrows(at.ac.tuwien.ifs.dbrepo.core.exception.MalformedException.class,
                () -> DataServiceSparkImpl.csvColumns(columns, new String[]{"id", "typo"}, true));
        assertEquals("file.header[1]", error.getField());
    }

}
