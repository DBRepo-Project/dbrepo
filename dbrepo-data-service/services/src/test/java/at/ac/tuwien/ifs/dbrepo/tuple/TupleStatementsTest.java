package at.ac.tuwien.ifs.dbrepo.tuple;

import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TupleDeleteDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TupleDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TupleUpdateDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Column;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.ColumnType;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.exception.NotAllowedException;
import at.ac.tuwien.ifs.dbrepo.core.exception.StorageNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.exception.TableMalformedException;
import at.ac.tuwien.ifs.dbrepo.core.exception.TupleMalformedException;
import at.ac.tuwien.ifs.dbrepo.core.storage.UploadMetadata;
import at.ac.tuwien.ifs.dbrepo.service.BlobParameters;
import at.ac.tuwien.ifs.dbrepo.service.StorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.PreparedStatement;
import java.sql.Types;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TupleStatementsTest {

    private static final Database DATABASE = Database.builder().internalName("db`x").build();
    private static final String OWNER_ID = "00000000-0000-0000-0000-000000000001";
    private static final String OTHER_ID = "00000000-0000-0000-0000-000000000002";
    private static final UploadOwner OWNER = UploadOwner.publisher(OWNER_ID);
    private static final UploadOwner OTHER = UploadOwner.publisher(OTHER_ID);

    private final StorageService storage = mock(StorageService.class);
    private final TupleStatements tuples = new TupleStatements(storage);

    private static Column column(String name, ColumnType type) {
        return Column.builder().internalName(name).columnType(type).build();
    }

    private static Column column(String name, ColumnType type, Long size, Long d) {
        return Column.builder().internalName(name).columnType(type).size(size).d(d).build();
    }

    private static Table table(Column... columns) {
        return Table.builder().internalName("t").columns(List.of(columns)).build();
    }

    private static Map<String, Object> values(Object... pairs) {
        if (pairs.length % 2 != 0) {
            throw new IllegalArgumentException("Expected key-value pairs");
        }
        final Map<String, Object> values = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            values.put((String) pairs[i], pairs[i + 1]);
        }
        return values;
    }

    private TupleParameter parse(Column column, Object value) throws Exception {
        return tuples.insert(DATABASE, table(column), new TupleDto(values(column.getInternalName(), value)),
                OWNER).parameters().getFirst();
    }

    /* SQL text */

    @Test
    void insertSqlNamesEveryColumnInRequestOrder() throws Exception {
        final var statement = tuples.insert(DATABASE, table(column("b", ColumnType.INT), column("a`b", ColumnType.TEXT)),
                new TupleDto(values("a`b", "x", "b", 1)), OWNER);
        assertEquals("INSERT INTO `db``x`.`t` (`a``b`, `b`) VALUES (?, ?);", statement.sql());
        assertEquals(List.of(new TupleParameter.Text("x"), new TupleParameter.Whole(BigInteger.ONE)),
                statement.parameters());
    }

    @Test
    void insertWithoutDataInsertsDefaults() throws Exception {
        final var statement = tuples.insert(DATABASE, table(column("a", ColumnType.INT)), new TupleDto(Map.of()),
                OWNER);
        assertEquals("INSERT INTO `db``x`.`t` () VALUES ();", statement.sql());
        assertEquals(List.of(), statement.parameters());
    }

    @Test
    void updateBindsDataThenKeysAndMatchesNullKeysWithIsNull() throws Exception {
        final var statement = tuples.update(DATABASE, table(column("id", ColumnType.INT),
                        column("v", ColumnType.TEXT), column("w", ColumnType.TEXT)),
                new TupleUpdateDto(values("v", "new"), values("id", 7, "w", null)), OWNER);
        assertEquals("UPDATE `db``x`.`t` SET `v` = ? WHERE `id` = ? AND `w` IS NULL;", statement.sql());
        assertEquals(List.of(new TupleParameter.Text("new"), new TupleParameter.Whole(BigInteger.valueOf(7))),
                statement.parameters());
    }

    @Test
    void deleteMatchesEveryKey() throws Exception {
        final var statement = tuples.delete(DATABASE, table(column("id", ColumnType.INT), column("w", ColumnType.TEXT)),
                new TupleDeleteDto(values("w", null, "id", "3")), OWNER);
        assertEquals("DELETE FROM `db``x`.`t` WHERE `w` IS NULL AND `id` = ?;", statement.sql());
        assertEquals(List.of(new TupleParameter.Whole(BigInteger.valueOf(3))), statement.parameters());
    }

    /* values */

    static Stream<Arguments> valid() {
        final byte[] bytes = {1, 2, 3, (byte) 255};
        return Stream.of(
                Arguments.of(column("c", ColumnType.DECIMAL, 38L, 20L), new BigDecimal("12345678901234567.12345678901234567890"),
                        new TupleParameter.Decimal(new BigDecimal("12345678901234567.12345678901234567890"))),
                Arguments.of(column("c", ColumnType.DECIMAL, 38L, 20L), "12345678901234567.12345678901234567890",
                        new TupleParameter.Decimal(new BigDecimal("12345678901234567.12345678901234567890"))),
                Arguments.of(column("c", ColumnType.DECIMAL, 5L, 2L), "1.2300", new TupleParameter.Decimal(new BigDecimal("1.2300"))),
                Arguments.of(column("c", ColumnType.DECIMAL, 10L, 2L), "0e-2000000000", new TupleParameter.Decimal(BigDecimal.ZERO)),
                Arguments.of(column("c", ColumnType.DECIMAL, 10L, 2L), "1.23" + "0".repeat(70), new TupleParameter.Decimal(new BigDecimal("1.23"))),
                Arguments.of(column("c", ColumnType.DECIMAL), "1.239", new TupleParameter.Decimal(new BigDecimal("1.239"))),
                Arguments.of(column("c", ColumnType.DECIMAL, 10L, 2L), 0.1, new TupleParameter.Decimal(new BigDecimal("0.1"))),
                Arguments.of(column("c", ColumnType.BIGINT), "18446744073709551615",
                        new TupleParameter.Whole(new BigInteger("18446744073709551615"))),
                Arguments.of(column("c", ColumnType.INT), 4294967295L, new TupleParameter.Whole(BigInteger.valueOf(4294967295L))),
                Arguments.of(column("c", ColumnType.INT), "2147483648", new TupleParameter.Whole(BigInteger.valueOf(2147483648L))),
                Arguments.of(column("c", ColumnType.SMALLINT), new BigDecimal("15.0"), new TupleParameter.Whole(BigInteger.valueOf(15))),
                Arguments.of(column("c", ColumnType.TINYINT), -3, new TupleParameter.Whole(BigInteger.valueOf(-3))),
                Arguments.of(column("c", ColumnType.SERIAL), 9L, new TupleParameter.Whole(BigInteger.valueOf(9))),
                Arguments.of(column("c", ColumnType.MEDIUMINT), " 12 ", new TupleParameter.Whole(BigInteger.valueOf(12))),
                Arguments.of(column("c", ColumnType.DOUBLE), "1e300", new TupleParameter.Real(1e300)),
                Arguments.of(column("c", ColumnType.FLOAT), 23.5, new TupleParameter.Real(23.5)),
                Arguments.of(column("c", ColumnType.BOOL), true, new TupleParameter.Bool(true)),
                Arguments.of(column("c", ColumnType.BOOL), "FALSE", new TupleParameter.Bool(false)),
                Arguments.of(column("c", ColumnType.BOOL), 1, new TupleParameter.Bool(true)),
                Arguments.of(column("c", ColumnType.BOOL), "0", new TupleParameter.Bool(false)),
                Arguments.of(column("c", ColumnType.BINARY), Base64.getEncoder().encodeToString(bytes), new TupleParameter.Bytes(bytes)),
                Arguments.of(column("c", ColumnType.VARBINARY), "", new TupleParameter.Bytes(new byte[0])),
                Arguments.of(column("c", ColumnType.BIT, 1L, null), true, new TupleParameter.Bool(true)),
                Arguments.of(column("c", ColumnType.BIT), 0, new TupleParameter.Bool(false)),
                Arguments.of(column("c", ColumnType.BIT, 64L, null), "18446744073709551615",
                        new TupleParameter.Whole(new BigInteger("18446744073709551615"))),
                Arguments.of(column("c", ColumnType.TEXT), 12, new TupleParameter.Text("12")),
                Arguments.of(column("c", ColumnType.CHAR), "x", new TupleParameter.Text("x")),
                Arguments.of(column("c", ColumnType.VARCHAR), "x", new TupleParameter.Text("x")),
                Arguments.of(column("c", ColumnType.TINYTEXT), "x", new TupleParameter.Text("x")),
                Arguments.of(column("c", ColumnType.MEDIUMTEXT), "x", new TupleParameter.Text("x")),
                Arguments.of(column("c", ColumnType.LONGTEXT), "x", new TupleParameter.Text("x")),
                Arguments.of(column("c", ColumnType.ENUM), "a", new TupleParameter.Text("a")),
                Arguments.of(column("c", ColumnType.SET), "a,b", new TupleParameter.Text("a,b")),
                Arguments.of(column("c", ColumnType.DATE), "2023-10-03", new TupleParameter.Text("2023-10-03")),
                Arguments.of(column("c", ColumnType.DATETIME), "2023-10-03 10:00:00", new TupleParameter.Text("2023-10-03 10:00:00")),
                Arguments.of(column("c", ColumnType.TIMESTAMP), "2023-10-03 10:00:00", new TupleParameter.Text("2023-10-03 10:00:00")),
                Arguments.of(column("c", ColumnType.TIME), "10:00:00", new TupleParameter.Text("10:00:00")),
                Arguments.of(column("c", ColumnType.YEAR), 2023, new TupleParameter.Text("2023")),
                Arguments.of(column("c", ColumnType.BLOB), "k.csv", new TupleParameter.Upload("k.csv")),
                Arguments.of(column("c", ColumnType.TINYBLOB), "k.csv", new TupleParameter.Upload("k.csv")),
                Arguments.of(column("c", ColumnType.MEDIUMBLOB), "k.csv", new TupleParameter.Upload("k.csv")),
                Arguments.of(column("c", ColumnType.LONGBLOB), "k.csv", new TupleParameter.Upload("k.csv")));
    }

    @ParameterizedTest
    @MethodSource("valid")
    void validValuesParseExactly(Column column, Object value, TupleParameter expected) throws Exception {
        assertEquals(expected, parse(column, value));
    }

    static Stream<Arguments> invalid() {
        return Stream.of(
                Arguments.of(column("c", ColumnType.DECIMAL, 5L, 2L), "1.239"),
                Arguments.of(column("c", ColumnType.DECIMAL, 10L, 0L), "1.5"),
                Arguments.of(column("c", ColumnType.DECIMAL, 10L, 2L), "abc"),
                Arguments.of(column("c", ColumnType.DECIMAL, 10L, 2L), true),
                Arguments.of(column("c", ColumnType.DECIMAL), "1e999999999"),
                Arguments.of(column("c", ColumnType.DECIMAL, 10L, 2L), "1e2147483647"),
                Arguments.of(column("c", ColumnType.DECIMAL), "1e2147483647"),
                Arguments.of(column("c", ColumnType.DECIMAL), "0e2147483647"),
                Arguments.of(column("c", ColumnType.DECIMAL), "100e2147483647"),
                Arguments.of(column("c", ColumnType.DECIMAL), "1e-2000000000"),
                Arguments.of(column("c", ColumnType.DECIMAL, 10L, 2L), "1e-2000000000"),
                Arguments.of(column("c", ColumnType.INT), "1.5"),
                Arguments.of(column("c", ColumnType.INT), "zz"),
                Arguments.of(column("c", ColumnType.BIGINT), false),
                Arguments.of(column("c", ColumnType.BIGINT), "1e999999999"),
                Arguments.of(column("c", ColumnType.BIGINT), "1e2147483647"),
                Arguments.of(column("c", ColumnType.BIGINT), "1e-2147483647"),
                Arguments.of(column("c", ColumnType.DOUBLE), "NaN"),
                Arguments.of(column("c", ColumnType.DOUBLE), "1e400"),
                Arguments.of(column("c", ColumnType.FLOAT), "0x1p3"),
                Arguments.of(column("c", ColumnType.BOOL), "maybe"),
                Arguments.of(column("c", ColumnType.BOOL), 2),
                Arguments.of(column("c", ColumnType.BOOL), "yes"),
                Arguments.of(column("c", ColumnType.BINARY), "not base64!"),
                Arguments.of(column("c", ColumnType.VARBINARY), 5),
                Arguments.of(column("c", ColumnType.BIT, 1L, null), "maybe"),
                Arguments.of(column("c", ColumnType.BIT, 8L, null), -1),
                Arguments.of(column("c", ColumnType.BIT, 8L, null), "zz"),
                Arguments.of(column("c", ColumnType.TEXT), Map.of("a", 1)),
                Arguments.of(column("c", ColumnType.VARCHAR), List.of(1, 2)),
                Arguments.of(column("c", ColumnType.DATE), Map.of("year", 2024)),
                Arguments.of(column("c", ColumnType.BLOB), 123),
                Arguments.of(column("c", ColumnType.BLOB), Map.of("key", "k.csv")));
    }

    @ParameterizedTest
    @MethodSource("invalid")
    void invalidValuesNameTheColumnButNotTheValue(Column column, Object value) {
        final var error = assertThrows(TupleMalformedException.class, () -> parse(column, value));
        assertTrue(error.getMessage().contains("Column c "), error.getMessage());
        assertFalse(error.getMessage().contains(String.valueOf(value)), error.getMessage());
    }

    static Stream<Arguments> nulls() {
        return Stream.of(
                Arguments.of(ColumnType.BINARY, Types.BINARY), Arguments.of(ColumnType.VARBINARY, Types.VARBINARY),
                Arguments.of(ColumnType.BIT, Types.BIT), Arguments.of(ColumnType.DECIMAL, Types.DECIMAL),
                Arguments.of(ColumnType.BOOL, Types.BOOLEAN), Arguments.of(ColumnType.BLOB, Types.BLOB),
                Arguments.of(ColumnType.TEXT, Types.VARCHAR), Arguments.of(ColumnType.BIGINT, Types.BIGINT),
                Arguments.of(ColumnType.DATE, Types.DATE), Arguments.of(ColumnType.TIMESTAMP, Types.TIMESTAMP));
    }

    @ParameterizedTest
    @MethodSource("nulls")
    void nullIsBoundWithTheColumnsSqlType(ColumnType type, int sqlType) throws Exception {
        assertEquals(new TupleParameter.Null(sqlType), parse(column("c", type), null));
    }

    @Test
    void everyColumnTypeIsCovered() {
        final Set<ColumnType> valid = new HashSet<>();
        valid().forEach(arguments -> valid.add(((Column) arguments.get()[0]).getColumnType()));
        assertEquals(EnumSet.allOf(ColumnType.class), valid);
    }

    /* tuple shape */

    @Test
    void unknownColumnIsInvalidForEveryWriter() {
        final Table table = table(column("id", ColumnType.INT));
        final var error = assertThrows(TupleMalformedException.class,
                () -> tuples.insert(DATABASE, table, new TupleDto(values("nope", 1)), OWNER));
        assertFalse(error.getMessage().contains("nope"), error.getMessage());
        assertThrows(TupleMalformedException.class,
                () -> tuples.update(DATABASE, table, new TupleUpdateDto(values("nope", 1), values("id", 1)), OWNER));
        assertThrows(TupleMalformedException.class,
                () -> tuples.update(DATABASE, table, new TupleUpdateDto(values("id", 1), values("nope", 1)), OWNER));
        assertThrows(TupleMalformedException.class,
                () -> tuples.delete(DATABASE, table, new TupleDeleteDto(values("nope", null)), OWNER));
    }

    @Test
    void updatesAndDeletesNeedKeysAndUpdatesNeedData() {
        final Table table = table(column("id", ColumnType.INT));
        assertThrows(TupleMalformedException.class,
                () -> tuples.update(DATABASE, table, new TupleUpdateDto(values("id", 1), Map.of()), OWNER));
        assertThrows(TupleMalformedException.class,
                () -> tuples.update(DATABASE, table, new TupleUpdateDto(Map.of(), values("id", 1)), OWNER));
        assertThrows(TupleMalformedException.class,
                () -> tuples.delete(DATABASE, table, new TupleDeleteDto(Map.of()), OWNER));
    }

    @Test
    void tableWithoutKnownColumnsIsMalformed() {
        assertThrows(TableMalformedException.class, () -> tuples.insert(DATABASE, table(),
                new TupleDto(values("id", 1)), OWNER));
    }

    /* Uploads */

    @Test
    void ownerIsOnlyResolvedWhenAnUploadIsNamed() throws Exception {
        final UploadOwner anonymous = UploadOwner.caller(null);
        tuples.insert(DATABASE, table(column("id", ColumnType.INT)), new TupleDto(values("id", 1)), anonymous);
        assertThrows(NotAllowedException.class, () -> tuples.insert(DATABASE, table(column("raw", ColumnType.BLOB)),
                new TupleDto(values("raw", "k.csv")), anonymous));
        verifyNoInteractions(storage);
    }

    @Test
    void publisherMustBeCanonicalUuidWhileSystemOwnerIsExplicit() throws Exception {
        final Table table = table(column("raw", ColumnType.BLOB));
        for (String invalid : Arrays.asList(null, "", "not-a-uuid", UploadMetadata.SYSTEM_OWNER)) {
            assertThrows(NotAllowedException.class, () -> tuples.insert(DATABASE, table,
                    new TupleDto(values("raw", "k.csv")), UploadOwner.publisher(invalid)));
        }
        verifyNoInteractions(storage);

        tuples.insert(DATABASE, table, new TupleDto(values("raw", "k.csv")), UploadOwner.system());
        verify(storage).requireUploadOwner("k.csv", UploadMetadata.SYSTEM_OWNER);
    }

    @Test
    void everyUploadIsCheckedInOrderOnceAfterAllValuesParse() throws Exception {
        final Table table = table(column("id", ColumnType.INT), column("a", ColumnType.BLOB), column("b", ColumnType.LONGBLOB));
        assertThrows(TupleMalformedException.class, () -> tuples.update(DATABASE, table,
                new TupleUpdateDto(values("a", "1.csv"), values("id", "x")), OWNER));
        verifyNoInteractions(storage);

        tuples.update(DATABASE, table, new TupleUpdateDto(values("a", "1.csv", "b", "1.csv"), values("b", "2.csv")),
                OWNER);
        final InOrder order = inOrder(storage);
        order.verify(storage).requireUploadOwner("1.csv", OWNER_ID);
        order.verify(storage).requireUploadOwner("2.csv", OWNER_ID);
        order.verifyNoMoreInteractions();
    }

    @Test
    void foreignUploadIsRefused() throws Exception {
        doThrow(new StorageNotFoundException("Upload not found")).when(storage).requireUploadOwner("k.csv", OTHER_ID);
        assertThrows(StorageNotFoundException.class, () -> tuples.delete(DATABASE, table(column("raw", ColumnType.BLOB)),
                new TupleDeleteDto(values("raw", "k.csv")), OTHER));
    }

    /* binding */

    @Test
    void bindWritesEveryParameterKindInOrder() throws Exception {
        final byte[] rawBytes = {1, 2, (byte) 255};
        final InputStream uploadStream = new ByteArrayInputStream(rawBytes);
        when(storage.getObject("k.csv")).thenReturn(uploadStream);

        final Table table = table(
                column("n", ColumnType.BINARY),
                column("t", ColumnType.VARCHAR),
                column("min_long", ColumnType.BIGINT),
                column("max_long", ColumnType.BIGINT),
                column("above_long", ColumnType.BIGINT),
                column("below_long", ColumnType.BIGINT),
                column("dec", ColumnType.DECIMAL, 10L, 2L),
                column("r", ColumnType.DOUBLE),
                column("b", ColumnType.BOOL),
                column("bin", ColumnType.VARBINARY),
                column("up", ColumnType.BLOB));
        final Map<String, Object> row = values(
                "n", null,
                "t", "hi",
                "min_long", Long.MIN_VALUE,
                "max_long", Long.MAX_VALUE,
                "above_long", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE),
                "below_long", BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.ONE),
                "dec", "0e-2000000000",
                "r", 1.5,
                "b", true,
                "bin", Base64.getEncoder().encodeToString(rawBytes),
                "up", "k.csv");
        final TupleStatement.Insert statement = tuples.insert(DATABASE, table, new TupleDto(row),
                OWNER);
        final PreparedStatement prepared = mock(PreparedStatement.class);

        try (BlobParameters blobs = new BlobParameters(storage)) {
            statement.bind(prepared, blobs);
        }

        final InOrder order = inOrder(prepared);
        order.verify(prepared).setNull(1, Types.BINARY);
        order.verify(prepared).setString(2, "hi");
        order.verify(prepared).setLong(3, Long.MIN_VALUE);
        order.verify(prepared).setLong(4, Long.MAX_VALUE);
        order.verify(prepared).setBigDecimal(5, new BigDecimal("9223372036854775808"));
        order.verify(prepared).setBigDecimal(6, new BigDecimal("-9223372036854775809"));
        order.verify(prepared).setBigDecimal(7, BigDecimal.ZERO);
        order.verify(prepared).setDouble(8, 1.5);
        order.verify(prepared).setBoolean(9, true);
        order.verify(prepared).setBytes(10, rawBytes);
        order.verify(prepared).setBinaryStream(11, uploadStream);
        order.verifyNoMoreInteractions();
    }

}
