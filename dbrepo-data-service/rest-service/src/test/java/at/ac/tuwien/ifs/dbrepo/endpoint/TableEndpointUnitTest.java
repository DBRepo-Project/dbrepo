package at.ac.tuwien.ifs.dbrepo.endpoint;

import at.ac.tuwien.ifs.dbrepo.core.api.database.AccessTypeDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.query.ImportDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.*;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.DataReplicationDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Column;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.ColumnType;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.exception.*;
import at.ac.tuwien.ifs.dbrepo.core.test.BaseTest;
import at.ac.tuwien.ifs.dbrepo.endpoints.TableEndpoint;
import at.ac.tuwien.ifs.dbrepo.gateway.MetadataServiceGateway;
import at.ac.tuwien.ifs.dbrepo.service.*;
import at.ac.tuwien.ifs.dbrepo.service.impl.ReplicationInboxService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.MediaType;
import lombok.extern.slf4j.Slf4j;
import at.ac.tuwien.ifs.dbrepo.service.QueryResultStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static at.ac.tuwien.ifs.dbrepo.core.test.utils.EndpointUtils.jwtPrincipal;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Slf4j
@SpringBootTest
@ExtendWith(SpringExtension.class)
public class TableEndpointUnitTest extends BaseTest {

    @MockitoBean
    private at.ac.tuwien.ifs.dbrepo.service.StorageService storageService;

    @Autowired
    private TableEndpoint tableEndpoint;

    @MockitoBean
    private HttpServletRequest httpServletRequest;

    @MockitoBean
    private TableService tableService;

    @MockitoBean
    private ReplicationInboxService replicationInboxService;

    @MockitoBean
    private SubsetService subsetService;

    @MockitoBean
    private DatabaseService databaseService;

    @MockitoBean
    private MetadataService metadataService;

    @MockitoBean
    private MetadataServiceGateway metadataServiceGateway;

    @MockitoBean
    private DataService dataService;


    public static Stream<Arguments> size_arguments() {
        return Stream.of(
                Arguments.arguments("zero", 0L),
                Arguments.arguments("neg zero", -0L),
                Arguments.arguments("negative", -1L)
        );
    }

    public static Stream<Arguments> anyAccess_parameters() {
        return Stream.of(
                Arguments.arguments("read", AccessTypeDto.READ),
                Arguments.arguments("write_own", AccessTypeDto.WRITE_OWN),
                Arguments.arguments("write_all", AccessTypeDto.WRITE_ALL)
        );
    }

    private Database secondaryReplicaDatabase() {
        return Database.builder()
                .id(DATABASE_3_CACHE.getId())
                .internalName(DATABASE_3_CACHE.getInternalName())
                .isPublic(DATABASE_3_CACHE.getIsPublic())
                .isSchemaPublic(DATABASE_3_CACHE.getIsSchemaPublic())
                .isDashboardEnabled(DATABASE_3_CACHE.getIsDashboardEnabled())
                .container(DATABASE_3_CACHE.getContainer())
                .ownedBy(DATABASE_3_CACHE.getOwnedBy())
                .accesses(DATABASE_3_CACHE.getAccesses())
                .tables(DATABASE_3_CACHE.getTables())
                .views(DATABASE_3_CACHE.getViews())
                .subsets(DATABASE_3_CACHE.getSubsets())
                .replicaUrls(Map.of("http://localhost", DATABASE_3_ID))
                .creationLocation("http://primary.example")
                .build();
    }

    private Table replicatedTable() {
        final List<Column> columns = new ArrayList<>(TABLE_8_CACHE.getColumns());
        columns.add(Column.builder()
                .internalName("replication_key")
                .columnType(ColumnType.VARCHAR)
                .build());
        return Table.builder()
                .id(TABLE_8_CACHE.getId())
                .internalName(TABLE_8_CACHE.getInternalName())
                .isPublic(TABLE_8_CACHE.getIsPublic())
                .isSchemaPublic(TABLE_8_CACHE.getIsSchemaPublic())
                .ownedBy(TABLE_8_CACHE.getOwnedBy())
                .columns(columns)
                .build();
    }

    @Test
    @WithMockUser(username = USER_LOCAL_ADMIN_USERNAME, authorities = {"system"})
    public void create_succeeds() throws DatabaseUnavailableException, TableMalformedException, TableExistsException,
            RemoteUnavailableException, SQLException, DatabaseNotFoundException, TableNotFoundException,
            QueryMalformedException, MetadataServiceException, ContainerNotFoundException {

        /* mock */
        when(metadataService.getDatabase(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);
        when(tableService.create(any(Database.class), any(CreateTableDto.class)))
                .thenReturn(TABLE_3_DTO);
        when(tableService.inspect(any(Database.class), anyString()))
                .thenReturn(TABLE_3_DTO);

        /* test */
        final ResponseEntity<TableDto> response = tableEndpoint.create(DATABASE_1_ID, TABLE_4_CREATE_DTO);
        assertEquals(HttpStatus.CREATED, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_LOCAL_ADMIN_USERNAME)
    public void create_noRole_fails() {

        /* test */
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> {
            tableEndpoint.create(DATABASE_1_ID, TABLE_4_CREATE_DTO);
        });
    }

    @Test
    @WithMockUser(username = USER_LOCAL_ADMIN_USERNAME, authorities = {"system"})
    public void create_databaseNotFound_fails() throws DatabaseNotFoundException, RemoteUnavailableException,
            MetadataServiceException {

        /* mock */
        doThrow(DatabaseNotFoundException.class)
                .when(metadataService)
                .getDatabase(DATABASE_1_ID);

        /* test */
        assertThrows(DatabaseNotFoundException.class, () -> {
            tableEndpoint.create(DATABASE_1_ID, TABLE_4_CREATE_DTO);
        });
    }

    @Test
    @WithMockUser(username = USER_LOCAL_ADMIN_USERNAME, authorities = {"system"})
    public void create_unavailable_fails() throws TableMalformedException, DatabaseNotFoundException, SQLException,
            TableExistsException, RemoteUnavailableException, TableNotFoundException, MetadataServiceException {

        /* mock */
        when(metadataService.getDatabase(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);
        doThrow(SQLException.class)
                .when(tableService)
                .create(DATABASE_1_CACHE, TABLE_4_CREATE_DTO);

        /* test */
        assertThrows(DatabaseUnavailableException.class, () -> {
            tableEndpoint.create(DATABASE_1_ID, TABLE_4_CREATE_DTO);
        });
    }

    @Test
    @WithMockUser(username = USER_LOCAL_ADMIN_USERNAME, authorities = {"system"})
    public void create_missingPrimaryKey_fails() {
        final CreateTableDto request = CreateTableDto.builder()
                .name(TABLE_1_NAME)
                .description(TABLE_1_DESCRIPTION)
                .columns(TABLE_1_COLUMNS_CREATE_DTO)
                .constraints(TABLE_1_CONSTRAINTS_CREATE_INVALID_DTO) // <<<
                .build();

        /* test */
        assertThrows(TableMalformedException.class, () -> {
            tableEndpoint.create(DATABASE_1_ID, request);
        });
    }

    @Test
    @WithAnonymousUser
    public void statistic_publicData_succeeds() throws DatabaseUnavailableException, TableNotFoundException, SQLException,
            TableMalformedException, RemoteUnavailableException, MetadataServiceException, DatabaseNotFoundException,
            NotAllowedException {

        /* mock */
        DATABASE_2_CACHE.setTables(List.of(TABLE_6_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_2_ID))
                .thenReturn(DATABASE_2_CACHE);
        when(tableService.getStatistics(any(Database.class), any(UUID.class), anyString()))
                .thenReturn(TABLE_6_STATISTIC_DTO);

        /* test */
        final ResponseEntity<TableStatisticDto> response = tableEndpoint.getStatistic(DATABASE_2_ID, TABLE_6_ID, null);
        assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @Test
    @WithAnonymousUser
    public void statistic_privateDataNotAllowed_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.getStatistic(DATABASE_3_ID, TABLE_8_ID, null);
        });
    }

    @Test
    @WithAnonymousUser
    public void statistic_unavailable_fails() throws TableNotFoundException, TableMalformedException,
            RemoteUnavailableException, MetadataServiceException, SQLException, DatabaseNotFoundException {

        /* mock */
        DATABASE_2_CACHE.setTables(List.of(TABLE_7_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_2_ID))
                .thenReturn(DATABASE_2_CACHE);
        doThrow(SQLException.class)
                .when(tableService)
                .getStatistics(any(Database.class), any(UUID.class), anyString());

        /* test */
        assertThrows(DatabaseUnavailableException.class, () -> {
            tableEndpoint.getStatistic(DATABASE_2_ID, TABLE_7_ID, null);
        });
    }

    @Test
    @WithAnonymousUser
    public void statistic_notFound_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of());

        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID)).thenReturn(DATABASE_1_CACHE);

        /* test */
        assertThrows(TableNotFoundException.class, () -> {
            tableEndpoint.getStatistic(DATABASE_1_ID, TABLE_1_ID, null);
        });
    }

    @Test
    @WithMockUser(username = USER_LOCAL_ADMIN_USERNAME, authorities = {"system"})
    public void delete_succeeds() throws RemoteUnavailableException, DatabaseUnavailableException,
            TableNotFoundException, QueryMalformedException, SQLException, MetadataServiceException,
            DatabaseNotFoundException {

        /* mock */
        when(metadataService.getTable(DATABASE_1_ID, TABLE_1_ID))
                .thenReturn(TABLE_1_CACHE);
        when(metadataService.getDatabase(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);
        doNothing()
                .when(tableService)
                .delete(DATABASE_1_CACHE, TABLE_1_CACHE);

        /* test */
        final ResponseEntity<Void> response = tableEndpoint.delete(DATABASE_1_ID, TABLE_1_ID);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_LOCAL_ADMIN_USERNAME)
    public void delete_noRole_fails() {

        /* test */
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> {
            tableEndpoint.delete(DATABASE_1_ID, TABLE_1_ID);
        });
    }

    @Test
    @WithMockUser(username = USER_LOCAL_ADMIN_USERNAME, authorities = {"system"})
    public void delete_tableNotFound_fails() throws RemoteUnavailableException, TableNotFoundException,
            MetadataServiceException {

        /* mock */
        doThrow(TableNotFoundException.class)
                .when(metadataService)
                .getTable(DATABASE_1_ID, TABLE_1_ID);

        /* test */
        assertThrows(TableNotFoundException.class, () -> {
            tableEndpoint.delete(DATABASE_1_ID, TABLE_1_ID);
        });
    }

    @Test
    @WithMockUser(username = USER_LOCAL_ADMIN_USERNAME, authorities = {"system"})
    public void delete_unavailable_fails() throws RemoteUnavailableException, TableNotFoundException, SQLException,
            MetadataServiceException, QueryMalformedException, DatabaseNotFoundException {

        /* mock */
        when(metadataService.getTable(DATABASE_1_ID, TABLE_1_ID))
                .thenReturn(TABLE_1_CACHE);
        when(metadataService.getDatabase(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);
        doThrow(SQLException.class)
                .when(tableService)
                .delete(any(Database.class), any(Table.class));

        /* test */
        assertThrows(DatabaseUnavailableException.class, () -> {
            tableEndpoint.delete(DATABASE_1_ID, TABLE_1_ID);
        });
    }

    @Test
    @WithAnonymousUser
    public void getData_publicDataPrivateSchema_succeeds() throws DatabaseUnavailableException, TableNotFoundException,
            RemoteUnavailableException, PaginationException, MetadataServiceException, NotAllowedException,
            DatabaseNotFoundException, FormatNotAvailableException, MalformedException, ColumnNotFoundException,
            StorageNotFoundException, ImageInvalidException, AnalyseDataTypesException, SQLException, QueryMalformedException {

        /* mock */
        DATABASE_2_CACHE.setTables(List.of(TABLE_6_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_2_ID))
                .thenReturn(DATABASE_2_CACHE);
        when(tableService.getPrimaryKeyColumns(DATABASE_2_CACHE, TABLE_6_CACHE.getInternalName()))
                .thenReturn(List.of("id"));
        when(httpServletRequest.getMethod())
                .thenReturn("GET");
        when(dataService.query(any(Database.class), anyString()))
                .thenReturn(mock(QueryResultStream.class));

        /* test */
        final ResponseEntity<?> response = tableEndpoint.getData(DATABASE_2_ID, TABLE_6_ID, null, null, null, null, null, MediaType.APPLICATION_JSON, httpServletRequest, null);
        assertEquals(HttpStatus.OK, response.getStatusCode());

    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "2025-07-01T09:44:47Z")
    @WithAnonymousUser
    public void getData_head_succeeds(Instant timestamp) throws DatabaseUnavailableException, TableNotFoundException,
            SQLException, QueryMalformedException, RemoteUnavailableException, PaginationException,
            MetadataServiceException, NotAllowedException, DatabaseNotFoundException, FormatNotAvailableException,
            MalformedException, ColumnNotFoundException, StorageNotFoundException, ImageInvalidException,
            AnalyseDataTypesException {

        /* mock */
        DATABASE_2_CACHE.setTables(List.of(TABLE_5_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_2_ID))
                .thenReturn(DATABASE_2_CACHE);
        when(tableService.getCount(any(Database.class), anyString(), eq(timestamp)))
                .thenReturn(3L);
        when(httpServletRequest.getMethod())
                .thenReturn("HEAD");

        /* test */
        final ResponseEntity<?> response = tableEndpoint.getData(DATABASE_2_ID, TABLE_5_ID, timestamp, null, null, null, null, MediaType.APPLICATION_JSON, httpServletRequest, null);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getHeaders().get("Access-Control-Expose-Headers"));
        assertEquals("X-Count", response.getHeaders().get("Access-Control-Expose-Headers").get(0));
        assertNotNull(response.getHeaders().get("X-Count"));
        assertEquals("3", response.getHeaders().get("X-Count").get(0));

    }

    @Test
    @WithAnonymousUser
    public void getData_privateAnonymous_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));

        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID)).thenReturn(DATABASE_1_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.getData(DATABASE_1_ID, TABLE_1_ID, null, null, null, null, null, MediaType.APPLICATION_JSON, httpServletRequest, null);
        });
    }

    @Test
    @WithMockUser(username = USER_4_USERNAME)
    public void getData_privateNoAccess_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.getData(DATABASE_1_ID, TABLE_1_ID, null, null, null, null, null, MediaType.APPLICATION_JSON, httpServletRequest, USER_4_PRINCIPAL);
        });
    }

    @Test
    @WithAnonymousUser
    public void getData_notAllowed_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(httpServletRequest.getMethod())
                .thenReturn("GET");

        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID)).thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.getData(DATABASE_3_ID, TABLE_8_ID, null, null, null, null, null, MediaType.APPLICATION_JSON, httpServletRequest, null);
        });
    }

    @Test
    @WithMockUser(username = USER_2_USERNAME)
    public void getData_privateAccessUnavailable_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        doThrow(RemoteUnavailableException.class)
                .when(metadataServiceGateway)
                .getDatabaseById(DATABASE_1_ID);
        when(httpServletRequest.getMethod())
                .thenReturn("GET");

        /* test */
        assertThrows(RemoteUnavailableException.class, () -> {
            tableEndpoint.getData(DATABASE_1_ID, TABLE_1_ID, null, null, null, null, null, MediaType.APPLICATION_JSON, httpServletRequest, USER_2_PRINCIPAL);
        });
    }

    @ParameterizedTest
    @WithMockUser(username = USER_2_USERNAME)
    @MethodSource("anyAccess_parameters")
    public void getData_private_succeeds(String name, AccessTypeDto type) throws DatabaseUnavailableException,
            TableNotFoundException, RemoteUnavailableException, PaginationException, MetadataServiceException,
            NotAllowedException, DatabaseNotFoundException, FormatNotAvailableException, MalformedException,
            ColumnNotFoundException, StorageNotFoundException, ImageInvalidException, AnalyseDataTypesException,
            SQLException, QueryMalformedException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);
        when(tableService.getPrimaryKeyColumns(DATABASE_1_CACHE, TABLE_1_CACHE.getInternalName()))
                .thenReturn(List.of("id"));
        when(httpServletRequest.getMethod())
                .thenReturn("GET");
        when(dataService.query(any(Database.class), anyString()))
                .thenReturn(mock(QueryResultStream.class));

        /* test */
        final ResponseEntity<?> response = tableEndpoint.getData(DATABASE_1_ID, TABLE_1_ID, null, null, null, null, null, MediaType.APPLICATION_JSON, httpServletRequest, USER_2_PRINCIPAL);
        assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_2_USERNAME)
    public void getData_defaultPrimaryKeySort_succeeds() throws DatabaseUnavailableException, TableNotFoundException,
            RemoteUnavailableException, PaginationException, MetadataServiceException, NotAllowedException,
            DatabaseNotFoundException, FormatNotAvailableException, MalformedException, ColumnNotFoundException,
            StorageNotFoundException, ImageInvalidException, AnalyseDataTypesException, SQLException,
            QueryMalformedException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);
        when(tableService.getPrimaryKeyColumns(DATABASE_1_CACHE, TABLE_1_CACHE.getInternalName()))
                .thenReturn(List.of("date", "id"));
        when(httpServletRequest.getMethod())
                .thenReturn("GET");
        when(dataService.query(any(Database.class), anyString()))
                .thenReturn(mock(QueryResultStream.class));

        /* test */
        final ResponseEntity<?> response = tableEndpoint.getData(DATABASE_1_ID, TABLE_1_ID, null, null, null, null, null, MediaType.APPLICATION_JSON, httpServletRequest, USER_2_PRINCIPAL);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        verify(tableService, never()).inspect(any(Database.class), anyString());
        verify(dataService).query(eq(DATABASE_1_CACHE),
                contains("ORDER BY `tbl2`.`date` ASC, `tbl2`.`id` ASC"));
    }

    @Test
    @WithMockUser(username = USER_2_USERNAME)
    public void getData_explicitSort_succeeds() throws DatabaseUnavailableException, TableNotFoundException,
            RemoteUnavailableException, PaginationException, MetadataServiceException, NotAllowedException,
            DatabaseNotFoundException, FormatNotAvailableException, MalformedException, ColumnNotFoundException,
            StorageNotFoundException, ImageInvalidException, AnalyseDataTypesException, SQLException,
            QueryMalformedException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);
        when(httpServletRequest.getMethod())
                .thenReturn("GET");
        when(dataService.query(any(Database.class), anyString()))
                .thenReturn(mock(QueryResultStream.class));

        /* test */
        final ResponseEntity<?> response = tableEndpoint.getData(DATABASE_1_ID, TABLE_1_ID, null, null, null, "date", "desc", MediaType.APPLICATION_JSON, httpServletRequest, USER_2_PRINCIPAL);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        verify(tableService, never()).inspect(any(Database.class), anyString());
        verify(tableService, never()).getPrimaryKeyColumns(any(Database.class), anyString());
        verify(dataService).query(eq(DATABASE_1_CACHE),
                contains("ORDER BY `tbl2`.`date` DESC"));
    }

    @Test
    @WithMockUser(username = USER_2_USERNAME)
    public void getData_invalidSortColumn_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException, SQLException, QueryMalformedException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);
        when(httpServletRequest.getMethod())
                .thenReturn("GET");

        /* test */
        assertThrows(ColumnNotFoundException.class, () -> {
            tableEndpoint.getData(DATABASE_1_ID, TABLE_1_ID, null, null, null, "missing_column", "asc", MediaType.APPLICATION_JSON, httpServletRequest, USER_2_PRINCIPAL);
        });
        verify(tableService, never()).inspect(any(Database.class), anyString());
        verify(dataService, never()).query(any(Database.class), anyString());
    }

    @Test
    @WithAnonymousUser
    public void getData_tableNotFound_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        DATABASE_3_CACHE.setTables(List.of());

        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID)).thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(TableNotFoundException.class, () -> {
            tableEndpoint.getData(DATABASE_3_ID, TABLE_8_ID, null, null, null, null, null, MediaType.APPLICATION_JSON, httpServletRequest, null);
        });
    }

    @Test
    @WithMockUser(username = USER_LOCAL_ADMIN_USERNAME, authorities = {"system"})
    public void getReplicationData_succeeds() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException, SQLException, QueryMalformedException,
            TableMalformedException, DatabaseUnavailableException, PaginationException {
        final ReplicationSynchronisationDataDto dto = ReplicationSynchronisationDataDto.builder()
                .tuples(List.of(TupleWithTimestampsDto.builder()
                        .data(Map.of("replication_key", "key-1"))
                        .replicationKey("key-1")
                        .insertedAt(Instant.now())
                        .build()))
                .build();

        /* mock */
        when(metadataService.getTable(DATABASE_3_ID, TABLE_8_ID))
                .thenReturn(TABLE_8_CACHE);
        when(metadataService.getDatabase(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        when(tableService.getReplicationData(eq(DATABASE_3_CACHE), eq(TABLE_8_CACHE), eq(0L), eq(100L),
                anyString()))
                .thenReturn(dto);

        /* test */
        final ResponseEntity<ReplicationSynchronisationDataDto> response = tableEndpoint.getReplicationData(
                DATABASE_3_ID, TABLE_8_ID, null, null);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertSame(dto, response.getBody());
    }

    @Test
    @WithMockUser(username = USER_LOCAL_ADMIN_USERNAME)
    public void getReplicationData_noRole_fails() {

        /* test */
        assertThrows(AccessDeniedException.class, () -> {
            tableEndpoint.getReplicationData(DATABASE_3_ID, TABLE_8_ID, null, null);
        });
    }

    @Test
    @WithMockUser(username = USER_LOCAL_ADMIN_USERNAME, authorities = {"system"})
    public void insertTupleForReplication_usesDurableInbox() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException, SQLException, QueryMalformedException,
            TableMalformedException, StorageUnavailableException, StorageNotFoundException,
            DatabaseUnavailableException {
        final Table table = replicatedTable();
        final DataReplicationDto request = DataReplicationDto.builder()
                .tuple(TupleWithTimestampsDto.builder()
                        .data(Map.of("replication_key", "key-1", COLUMN_8_1_INTERNAL_NAME, 1L))
                        .replicationKey("key-1")
                        .build())
                .build();
        final TupleWithTimestampsDto stored = TupleWithTimestampsDto.builder()
                .data(Map.of("replication_key", "key-1", COLUMN_8_1_INTERNAL_NAME, 1L))
                .replicationKey("key-1")
                .insertedAt(Instant.now())
                .build();

        /* mock */
        when(metadataService.getTable(DATABASE_3_ID, TABLE_8_ID))
                .thenReturn(table);
        when(metadataService.getDatabase(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        when(replicationInboxService.apply(DATABASE_3_CACHE, table, request, org.springframework.http.HttpMethod.POST))
                .thenReturn(stored);

        /* test */
        final ResponseEntity<TupleWithTimestampsDto> response = tableEndpoint.insertTupleForReplication(DATABASE_3_ID,
                TABLE_8_ID, request);
        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        assertSame(stored, response.getBody());
        verify(replicationInboxService).apply(DATABASE_3_CACHE, table, request, org.springframework.http.HttpMethod.POST);
        verify(tableService, never()).createTupleWithTimestamps(any(Database.class), any(Table.class),
                any(TupleDto.class));
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void insertRawTuple_succeeds() throws DatabaseUnavailableException, TableNotFoundException,
            TableMalformedException, NotAllowedException, QueryMalformedException, RemoteUnavailableException,
            SQLException, StorageUnavailableException, StorageNotFoundException, MetadataServiceException,
            DatabaseNotFoundException {
        final TupleDto request = TupleDto.builder()
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 7L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doNothing()
                .when(tableService)
                .createTuple(DATABASE_3_CACHE, TABLE_8_CACHE, request);
        doNothing()
                .when(metadataServiceGateway)
                .updateTableStatistics(DATABASE_3_ID, TABLE_8_ID, TOKEN_ACCESS_TOKEN);

        /* test */
        final ResponseEntity<Void> response = tableEndpoint.insertRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        assertEquals(HttpStatus.CREATED, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME)
    public void insertRawTuple_noRole_fails() throws DatabaseNotFoundException, RemoteUnavailableException,
            MetadataServiceException {
        final TupleDto request = TupleDto.builder()
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 7L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> {
            tableEndpoint.insertRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_3_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void insertRawTuple_tableNotFound_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final TupleDto request = TupleDto.builder()
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 7L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        DATABASE_3_CACHE.setTables(List.of());

        /* test */
        assertThrows(TableNotFoundException.class, () -> {
            tableEndpoint.insertRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_3_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void insertRawTuple_readAccess_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final TupleDto request = TupleDto.builder()
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 7L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.insertRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_3_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void insertRawTuple_unavailable_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, TableMalformedException, StorageUnavailableException, SQLException,
            QueryMalformedException, StorageNotFoundException, DatabaseNotFoundException {
        final TupleDto request = TupleDto.builder()
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 7L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doThrow(SQLException.class)
                .when(tableService)
                .createTuple(DATABASE_3_CACHE, TABLE_8_CACHE, request);

        /* test */
        assertThrows(DatabaseUnavailableException.class, () -> {
            tableEndpoint.insertRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void insertRawTuple_writeOwnAccess_succeeds() throws TableNotFoundException, RemoteUnavailableException,
            NotAllowedException, DatabaseUnavailableException, TableMalformedException, QueryMalformedException,
            StorageUnavailableException, StorageNotFoundException, MetadataServiceException, DatabaseNotFoundException {
        final TupleDto request = TupleDto.builder()
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 7L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        tableEndpoint.insertRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void insertRawTuple_writeOwnAccessForeign_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final TupleDto request = TupleDto.builder()
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 7L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.insertRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_3_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void insertRawTuple_writeAllAccessForeign_succeeds() throws TableNotFoundException,
            RemoteUnavailableException, NotAllowedException, DatabaseUnavailableException, TableMalformedException,
            QueryMalformedException, StorageUnavailableException, StorageNotFoundException, MetadataServiceException,
            DatabaseNotFoundException {
        final TupleDto request = TupleDto.builder()
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 7L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        tableEndpoint.insertRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void insertRawTuple_secondarySite_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException, SQLException, QueryMalformedException,
            TableMalformedException, StorageUnavailableException, StorageNotFoundException {
        final TupleDto request = TupleDto.builder()
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 7L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();
        final Database secondaryDatabase = secondaryReplicaDatabase();
        secondaryDatabase.setTables(List.of(TABLE_8_CACHE));

        /* mock */
        when(metadataService.getTable(DATABASE_3_ID, TABLE_8_ID))
                .thenReturn(TABLE_8_CACHE);
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(secondaryDatabase);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.insertRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        });
        verify(tableService, never()).createTuple(any(Database.class), any(Table.class), any(TupleDto.class));
        verify(tableService, never()).createTupleWithTimestamps(any(Database.class), any(Table.class), any(TupleDto.class));
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void updateTuple_succeeds() throws DatabaseUnavailableException, TableNotFoundException,
            TableMalformedException, NotAllowedException, QueryMalformedException, RemoteUnavailableException,
            SQLException, MetadataServiceException, DatabaseNotFoundException, StorageUnavailableException,
            StorageNotFoundException {
        final TupleUpdateDto request = TupleUpdateDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doNothing()
                .when(tableService)
                .updateTuple(DATABASE_3_CACHE, TABLE_8_CACHE, request);
        doNothing()
                .when(metadataServiceGateway)
                .updateTableStatistics(DATABASE_3_ID, TABLE_8_ID, TOKEN_ACCESS_TOKEN);

        /* test */
        final ResponseEntity<Void> response = tableEndpoint.updateRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME)
    public void updateTuple_noRole_fails() throws DatabaseNotFoundException, RemoteUnavailableException,
            MetadataServiceException {
        final TupleUpdateDto request = TupleUpdateDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> {
            tableEndpoint.updateRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_3_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void updateTuple_tableNotFound_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final TupleUpdateDto request = TupleUpdateDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        DATABASE_3_CACHE.setTables(List.of());

        /* test */
        assertThrows(TableNotFoundException.class, () -> {
            tableEndpoint.updateRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_3_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void updateTuple_readAccess_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final TupleUpdateDto request = TupleUpdateDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.updateRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_3_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void updateTuple_unavailable_fails() throws TableNotFoundException, RemoteUnavailableException, SQLException,
            MetadataServiceException, TableMalformedException, QueryMalformedException,
            DatabaseNotFoundException, StorageUnavailableException, StorageNotFoundException {
        final TupleUpdateDto request = TupleUpdateDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doThrow(SQLException.class)
                .when(tableService)
                .updateTuple(DATABASE_3_CACHE, TABLE_8_CACHE, request);

        /* test */
        assertThrows(DatabaseUnavailableException.class, () -> {
            tableEndpoint.updateRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void updateTuple_writeOwnAccess_succeeds() throws DatabaseUnavailableException, TableNotFoundException,
            TableMalformedException, NotAllowedException, QueryMalformedException, RemoteUnavailableException,
            SQLException, MetadataServiceException, DatabaseNotFoundException, StorageUnavailableException,
            StorageNotFoundException {
        final TupleUpdateDto request = TupleUpdateDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doNothing()
                .when(tableService)
                .updateTuple(DATABASE_3_CACHE, TABLE_8_CACHE, request);
        doNothing()
                .when(metadataServiceGateway)
                .updateTableStatistics(DATABASE_3_ID, TABLE_8_ID, TOKEN_ACCESS_TOKEN);

        /* test */
        final ResponseEntity<Void> response = tableEndpoint.updateRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"system"})
    public void update_succeeds() throws DatabaseUnavailableException, TableNotFoundException,
            TableMalformedException, RemoteUnavailableException, SQLException, MetadataServiceException,
            DatabaseNotFoundException {

        /* mock */
        when(metadataService.getTable(DATABASE_3_ID, TABLE_8_ID))
                .thenReturn(TABLE_8_CACHE);
        when(metadataService.getDatabase(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doNothing()
                .when(tableService)
                .update(DATABASE_3_CACHE, TABLE_8_CACHE, TABLE_8_UPDATE_DTO);

        /* test */
        final ResponseEntity<TableDto> response = tableEndpoint.update(DATABASE_3_ID, TABLE_8_ID, TABLE_8_UPDATE_DTO);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"system"})
    public void update_tableNotFound_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        when(metadataService.getDatabase(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doThrow(TableNotFoundException.class)
                .when(metadataService)
                .getTable(DATABASE_3_ID, TABLE_8_ID);

        /* test */
        assertThrows(TableNotFoundException.class, () -> {
            tableEndpoint.update(DATABASE_3_ID, TABLE_8_ID, TABLE_8_UPDATE_DTO);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"system"})
    public void update_unavailable_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        when(metadataService.getDatabase(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doThrow(RemoteUnavailableException.class)
                .when(metadataService)
                .getTable(DATABASE_3_ID, TABLE_8_ID);

        /* test */
        assertThrows(RemoteUnavailableException.class, () -> {
            tableEndpoint.update(DATABASE_3_ID, TABLE_8_ID, TABLE_8_UPDATE_DTO);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"system"})
    public void update_exception_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        when(metadataService.getDatabase(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doThrow(MetadataServiceException.class)
                .when(metadataService)
                .getTable(DATABASE_3_ID, TABLE_8_ID);

        /* test */
        assertThrows(MetadataServiceException.class, () -> {
            tableEndpoint.update(DATABASE_3_ID, TABLE_8_ID, TABLE_8_UPDATE_DTO);
        });
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void updateTuple_writeOwnAccessForeign_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final TupleUpdateDto request = TupleUpdateDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.updateRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_3_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void updateTuple_writeAllAccessForeign_succeeds() throws TableNotFoundException, RemoteUnavailableException,
            NotAllowedException, DatabaseUnavailableException, TableMalformedException, QueryMalformedException,
            SQLException, MetadataServiceException, DatabaseNotFoundException, StorageUnavailableException,
            StorageNotFoundException {
        final TupleUpdateDto request = TupleUpdateDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doNothing()
                .when(tableService)
                .updateTuple(DATABASE_3_CACHE, TABLE_8_CACHE, request);
        doNothing()
                .when(metadataServiceGateway)
                .updateTableStatistics(DATABASE_3_ID, TABLE_8_ID, TOKEN_ACCESS_TOKEN);

        /* test */
        final ResponseEntity<Void> response = tableEndpoint.updateRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void updateTuple_secondarySite_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException, SQLException, QueryMalformedException,
            TableMalformedException, StorageUnavailableException, StorageNotFoundException {
        final TupleUpdateDto request = TupleUpdateDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .data(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                    put(COLUMN_8_2_INTERNAL_NAME, 23.0);
                }})
                .build();
        final Database secondaryDatabase = secondaryReplicaDatabase();
        secondaryDatabase.setTables(List.of(TABLE_8_CACHE));

        /* mock */
        when(metadataService.getTable(DATABASE_3_ID, TABLE_8_ID))
                .thenReturn(TABLE_8_CACHE);
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(secondaryDatabase);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.updateRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        });
        verify(tableService, never()).updateTuple(any(Database.class), any(Table.class), any(TupleUpdateDto.class));
        verify(tableService, never()).updateTupleWithTimestamps(any(Database.class), any(Table.class), any(TupleUpdateDto.class));
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"delete-table-data"})
    public void deleteTuple_succeeds() throws DatabaseUnavailableException, TableNotFoundException,
            TableMalformedException, NotAllowedException, QueryMalformedException, RemoteUnavailableException,
            SQLException, MetadataServiceException, DatabaseNotFoundException, StorageUnavailableException,
            StorageNotFoundException {
        final TupleDeleteDto request = TupleDeleteDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doNothing()
                .when(tableService)
                .deleteTuple(DATABASE_3_CACHE, TABLE_8_CACHE, request);
        doNothing()
                .when(metadataServiceGateway)
                .updateTableStatistics(DATABASE_3_ID, TABLE_8_ID, TOKEN_ACCESS_TOKEN);

        /* test */
        final ResponseEntity<Void> response = tableEndpoint.deleteRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME)
    public void deleteTuple_noRole_fails() throws DatabaseNotFoundException, RemoteUnavailableException,
            MetadataServiceException {
        final TupleDeleteDto request = TupleDeleteDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .build();

        /* mock */
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> {
            tableEndpoint.deleteRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_3_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"delete-table-data"})
    public void deleteTuple_tableNotFound_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final TupleDeleteDto request = TupleDeleteDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .build();

        /* mock */
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        DATABASE_3_CACHE.setTables(List.of());

        /* test */
        assertThrows(TableNotFoundException.class, () -> {
            tableEndpoint.deleteRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_3_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"delete-table-data"})
    public void deleteTuple_readAccess_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final TupleDeleteDto request = TupleDeleteDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.deleteRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_3_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"delete-table-data"})
    public void deleteTuple_unavailable_fails() throws TableNotFoundException, RemoteUnavailableException, SQLException,
            MetadataServiceException, TableMalformedException, QueryMalformedException, DatabaseNotFoundException,
            StorageUnavailableException, StorageNotFoundException {
        final TupleDeleteDto request = TupleDeleteDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doThrow(SQLException.class)
                .when(tableService)
                .deleteTuple(DATABASE_3_CACHE, TABLE_8_CACHE, request);

        /* test */
        assertThrows(DatabaseUnavailableException.class, () -> {
            tableEndpoint.deleteRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"delete-table-data"})
    public void deleteTuple_writeOwnAccess_succeeds() throws TableNotFoundException, RemoteUnavailableException,
            NotAllowedException, TableMalformedException, SQLException, QueryMalformedException,
            DatabaseUnavailableException, MetadataServiceException, DatabaseNotFoundException,
            StorageUnavailableException, StorageNotFoundException {
        final TupleDeleteDto request = TupleDeleteDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doNothing()
                .when(tableService)
                .deleteTuple(DATABASE_3_CACHE, TABLE_8_CACHE, request);
        doNothing()
                .when(metadataServiceGateway)
                .updateTableStatistics(DATABASE_3_ID, TABLE_8_ID, TOKEN_ACCESS_TOKEN);

        /* test */
        final ResponseEntity<Void> response = tableEndpoint.deleteRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"delete-table-data"})
    public void deleteTuple_writeOwnAccessForeign_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final TupleDeleteDto request = TupleDeleteDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.deleteRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_3_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"delete-table-data"})
    public void deleteTuple_writeAllAccessForeign_succeeds() throws TableNotFoundException, RemoteUnavailableException,
            NotAllowedException, DatabaseUnavailableException, TableMalformedException, QueryMalformedException,
            SQLException, MetadataServiceException, DatabaseNotFoundException, StorageUnavailableException,
            StorageNotFoundException {
        final TupleDeleteDto request = TupleDeleteDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doNothing()
                .when(tableService)
                .deleteTuple(DATABASE_3_CACHE, TABLE_8_CACHE, request);
        doNothing()
                .when(metadataServiceGateway)
                .updateTableStatistics(DATABASE_3_ID, TABLE_8_ID, TOKEN_ACCESS_TOKEN);

        /* test */
        final ResponseEntity<Void> response = tableEndpoint.deleteRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"delete-table-data"})
    public void deleteTuple_secondarySite_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException, SQLException, QueryMalformedException,
            TableMalformedException, StorageUnavailableException, StorageNotFoundException {
        final TupleDeleteDto request = TupleDeleteDto.builder()
                .keys(new HashMap<>() {{
                    put(COLUMN_8_1_INTERNAL_NAME, 6L);
                }})
                .build();
        final Database secondaryDatabase = secondaryReplicaDatabase();
        secondaryDatabase.setTables(List.of(TABLE_8_CACHE));

        /* mock */
        when(metadataService.getTable(DATABASE_3_ID, TABLE_8_ID))
                .thenReturn(TABLE_8_CACHE);
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(secondaryDatabase);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.deleteRawTuple(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL);
        });
        verify(tableService, never()).deleteTuple(any(Database.class), any(Table.class), any(TupleDeleteDto.class));
        verify(tableService, never()).deleteTupleWithTimestamps(any(Database.class), any(Table.class), any(TupleDeleteDto.class));
    }

    @Test
    @WithAnonymousUser
    public void getHistory_succeeds() throws DatabaseUnavailableException, TableNotFoundException,
            RemoteUnavailableException, SQLException, NotAllowedException, MetadataServiceException,
            PaginationException, DatabaseNotFoundException {

        /* mock */
        DATABASE_2_CACHE.setTables(List.of(TABLE_5_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_2_ID))
                .thenReturn(DATABASE_2_CACHE);
        when(tableService.history(DATABASE_2_CACHE, TABLE_5_CACHE, null))
                .thenReturn(List.of());

        /* test */
        final ResponseEntity<List<TableHistoryDto>> response = tableEndpoint.getHistory(DATABASE_2_ID, TABLE_5_ID, null, null);
        assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @Test
    @WithAnonymousUser
    public void getHistory_privateNoRole_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.getHistory(DATABASE_1_ID, TABLE_1_ID, null, null);
        });
    }

    @ParameterizedTest
    @MethodSource("size_arguments")
    @WithAnonymousUser
    public void getHistory_invalidSize_fails(String name, Long size) {

        /* test */
        assertThrows(PaginationException.class, () -> {
            tableEndpoint.getHistory(DATABASE_1_ID, TABLE_1_ID, size, null);
        });
    }

    @Test
    @WithMockUser(username = USER_4_USERNAME)
    public void getHistory_privateNoAccess_fails() throws RemoteUnavailableException, TableNotFoundException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.getHistory(DATABASE_1_ID, TABLE_1_ID, null, USER_4_PRINCIPAL);
        });
    }

    @Test
    @WithMockUser(username = USER_2_USERNAME)
    public void getHistory_private_succeeds() throws NotAllowedException, RemoteUnavailableException, SQLException,
            TableNotFoundException, MetadataServiceException, DatabaseUnavailableException, PaginationException,
            DatabaseNotFoundException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);
        when(tableService.history(DATABASE_1_CACHE, TABLE_1_CACHE, 10L))
                .thenReturn(List.of());

        /* test */
        final ResponseEntity<List<TableHistoryDto>> response = tableEndpoint.getHistory(DATABASE_1_ID, TABLE_1_ID, null, USER_2_PRINCIPAL);
        assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @Test
    @WithAnonymousUser
    public void getHistory_unavailable_succeeds() throws RemoteUnavailableException, SQLException,
            TableNotFoundException, MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        DATABASE_2_CACHE.setTables(List.of(TABLE_5_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_2_ID))
                .thenReturn(DATABASE_2_CACHE);
        doThrow(SQLException.class)
                .when(tableService)
                .history(any(Database.class), any(Table.class), anyLong());

        /* test */
        assertThrows(DatabaseUnavailableException.class, () -> {
            tableEndpoint.getHistory(DATABASE_2_ID, TABLE_5_ID, null, null);
        });
    }

    @Test
    @WithAnonymousUser
    public void getHistory_tableNotFound_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        DATABASE_3_CACHE.setTables(List.of());

        /* test */
        assertThrows(TableNotFoundException.class, () -> {
            tableEndpoint.getHistory(DATABASE_3_ID, TABLE_8_ID, null, null);
        });
    }

    @Test
    @WithAnonymousUser
    public void getData_publicDataPrivateSchemaTextCsv_succeeds() throws TableNotFoundException, NotAllowedException,
            RemoteUnavailableException, MetadataServiceException, DatabaseNotFoundException,
            DatabaseUnavailableException, FormatNotAvailableException, PaginationException, MalformedException,
            ColumnNotFoundException, StorageNotFoundException, ImageInvalidException, AnalyseDataTypesException,
            SQLException, QueryMalformedException {

        /* mock */
        DATABASE_2_CACHE.setTables(List.of(TABLE_6_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_2_ID))
                .thenReturn(DATABASE_2_CACHE);
        when(tableService.getPrimaryKeyColumns(DATABASE_2_CACHE, TABLE_6_CACHE.getInternalName()))
                .thenReturn(List.of("id"));
        when(httpServletRequest.getMethod())
                .thenReturn("GET");
        when(dataService.query(any(Database.class), anyString()))
                .thenReturn(mock(QueryResultStream.class));

        /* test */
        final ResponseEntity<?> response = tableEndpoint.getData(DATABASE_2_ID, TABLE_6_ID, null, null, null, null, null, "text/csv", httpServletRequest, null);
        assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @ParameterizedTest
    @WithMockUser(username = USER_2_USERNAME)
    @MethodSource("anyAccess_parameters")
    public void getData_privateDataPrivateSchemaTextCsv_succeeds(String name, AccessTypeDto type)
            throws TableNotFoundException, NotAllowedException, RemoteUnavailableException, MetadataServiceException,
            DatabaseNotFoundException, DatabaseUnavailableException, FormatNotAvailableException, PaginationException,
            MalformedException, ColumnNotFoundException, StorageNotFoundException, ImageInvalidException,
            AnalyseDataTypesException, SQLException, QueryMalformedException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);
        when(tableService.getPrimaryKeyColumns(DATABASE_1_CACHE, TABLE_1_CACHE.getInternalName()))
                .thenReturn(List.of("id"));
        when(httpServletRequest.getMethod())
                .thenReturn("GET");
        when(dataService.query(any(Database.class), anyString()))
                .thenReturn(mock(QueryResultStream.class));

        /* test */
        final ResponseEntity<?> response = tableEndpoint.getData(DATABASE_1_ID, TABLE_1_ID, null, null, null, null, null, "text/csv", httpServletRequest, USER_2_PRINCIPAL);
        assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_4_USERNAME)
    public void exportData_privateNoAccess_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.getData(DATABASE_1_ID, TABLE_1_ID, null, null, null, null, null, "text/csv", httpServletRequest, null);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"system"})
    public void findAll_succeeds() throws DatabaseUnavailableException, TableNotFoundException,
            RemoteUnavailableException, SQLException, MetadataServiceException, DatabaseNotFoundException,
            DatabaseMalformedException {

        /* mock */
        when(metadataService.getDatabase(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        when(tableService.explore(DATABASE_3_CACHE))
                .thenReturn(List.of(TABLE_8_DTO));

        /* test */
        final ResponseEntity<List<TableDto>> response = tableEndpoint.findAll(DATABASE_3_ID);
        assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @Test
    @WithAnonymousUser
    public void findAll_anonymous_succeeds() {

        /* test */
        assertThrows(AccessDeniedException.class, () -> {
            tableEndpoint.findAll(DATABASE_3_ID);
        });
    }

    @Test
    @WithMockUser(username = USER_4_USERNAME)
    public void findAll_noRole_succeeds() {

        /* test */
        assertThrows(AccessDeniedException.class, () -> {
            tableEndpoint.findAll(DATABASE_3_ID);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"system"})
    public void findAll_unavailable_fails() throws TableNotFoundException, RemoteUnavailableException, SQLException,
            MetadataServiceException, DatabaseNotFoundException, DatabaseMalformedException {

        /* mock */
        when(metadataService.getDatabase(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doThrow(SQLException.class)
                .when(tableService)
                .explore(DATABASE_3_CACHE);

        /* test */
        assertThrows(DatabaseUnavailableException.class, () -> {
            tableEndpoint.findAll(DATABASE_3_ID);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_succeeds() throws TableNotFoundException, NotAllowedException, RemoteUnavailableException,
            MetadataServiceException, StorageNotFoundException, MalformedException, StorageUnavailableException,
            DatabaseUnavailableException, QueryMalformedException, SQLException, TableMalformedException,
            DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination(null)
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doNothing()
                .when(tableService)
                .importDataset(DATABASE_3_CACHE, TABLE_8_CACHE, request);
        doNothing()
                .when(metadataServiceGateway)
                .updateTableStatistics(DATABASE_3_ID, TABLE_8_ID, TOKEN_ACCESS_TOKEN);

        /* test */
        final ResponseEntity<Void> response = tableEndpoint.importDataset(DATABASE_3_ID, TABLE_8_ID, request, jwtPrincipal(USER_1_PRINCIPAL, USER_1_ID), TOKEN_ACCESS_TOKEN);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_4_USERNAME)
    public void importDataset_noRole_fails() {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* test */
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () -> {
            tableEndpoint.importDataset(DATABASE_3_ID, TABLE_8_ID, request, jwtPrincipal(USER_4_PRINCIPAL, USER_4_ID), TOKEN_ACCESS_TOKEN);
        });
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_tableNotFound_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of());

        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID)).thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(TableNotFoundException.class, () -> {
            tableEndpoint.importDataset(DATABASE_3_ID, TABLE_8_ID, request, jwtPrincipal(USER_3_PRINCIPAL, USER_3_ID), TOKEN_ACCESS_TOKEN);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_unavailable_fails() throws RemoteUnavailableException, TableNotFoundException,
            MetadataServiceException, StorageNotFoundException, MalformedException, StorageUnavailableException,
            SQLException, QueryMalformedException, TableMalformedException, DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doThrow(SQLException.class)
                .when(tableService)
                .importDataset(any(Database.class), any(Table.class), eq(request));

        /* test */
        assertThrows(DatabaseUnavailableException.class, () -> {
            tableEndpoint.importDataset(DATABASE_3_ID, TABLE_8_ID, request, jwtPrincipal(USER_1_PRINCIPAL, USER_1_ID), TOKEN_ACCESS_TOKEN);
        });
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_writeOwnAccess_fails() throws RemoteUnavailableException, TableNotFoundException,
            MetadataServiceException, StorageNotFoundException, MalformedException, StorageUnavailableException,
            SQLException, QueryMalformedException, TableMalformedException, DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);
        doThrow(SQLException.class)
                .when(tableService)
                .importDataset(any(Database.class), any(Table.class), eq(request));

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.importDataset(DATABASE_3_ID, TABLE_8_ID, request, jwtPrincipal(USER_3_PRINCIPAL, USER_3_ID), TOKEN_ACCESS_TOKEN);
        });
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_readAccess_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.importDataset(DATABASE_3_ID, TABLE_8_ID, request, jwtPrincipal(USER_3_PRINCIPAL, USER_3_ID), TOKEN_ACCESS_TOKEN);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_writeOwnAccess_succeeds() throws TableNotFoundException, RemoteUnavailableException,
            NotAllowedException, MetadataServiceException, StorageNotFoundException, MalformedException,
            StorageUnavailableException, DatabaseUnavailableException, QueryMalformedException,
            DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        tableEndpoint.importDataset(DATABASE_3_ID, TABLE_8_ID, request, jwtPrincipal(USER_1_PRINCIPAL, USER_1_ID), TOKEN_ACCESS_TOKEN);
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_writeOwnAccessForeign_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.importDataset(DATABASE_3_ID, TABLE_8_ID, request, jwtPrincipal(USER_3_PRINCIPAL, USER_3_ID), TOKEN_ACCESS_TOKEN);
        });
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_writeAllAccessForeign_succeeds() throws TableNotFoundException,
            RemoteUnavailableException, NotAllowedException, MetadataServiceException, StorageNotFoundException,
            MalformedException, StorageUnavailableException, DatabaseUnavailableException, QueryMalformedException,
            DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(DATABASE_3_CACHE);

        /* test */
        tableEndpoint.importDataset(DATABASE_3_ID, TABLE_8_ID, request, jwtPrincipal(USER_1_PRINCIPAL, USER_1_ID), TOKEN_ACCESS_TOKEN);
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_secondarySite_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException, StorageNotFoundException, MalformedException,
            StorageUnavailableException, SQLException, QueryMalformedException, TableMalformedException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();
        final Database secondaryDatabase = secondaryReplicaDatabase();
        secondaryDatabase.setTables(List.of(TABLE_8_CACHE));

        /* mock */
        when(metadataService.getTable(DATABASE_3_ID, TABLE_8_ID))
                .thenReturn(TABLE_8_CACHE);
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID))
                .thenReturn(secondaryDatabase);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.importDataset(DATABASE_3_ID, TABLE_8_ID, request, USER_1_PRINCIPAL, TOKEN_ACCESS_TOKEN);
        });
        verify(tableService, never()).importDataset(any(Database.class), any(Table.class), any(ImportDto.class));
        verify(metadataServiceGateway, never()).updateTableStatistics(any(UUID.class), any(UUID.class), anyString());
    }

    @Test
    @WithMockUser(username = USER_3_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_privateWriteAllForeign_succeeds() throws TableNotFoundException,
            RemoteUnavailableException, NotAllowedException, MetadataServiceException, StorageNotFoundException,
            MalformedException, StorageUnavailableException, DatabaseUnavailableException, QueryMalformedException,
            DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);

        /* test */
        final ResponseEntity<Void> response = tableEndpoint.importDataset(DATABASE_1_ID, TABLE_1_ID, request, jwtPrincipal(USER_3_PRINCIPAL, USER_3_ID), TOKEN_ACCESS_TOKEN);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
    }

    @Test
    @WithMockUser(username = USER_2_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_privateWriteOwnForeign_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.importDataset(DATABASE_1_ID, TABLE_1_ID, request, jwtPrincipal(USER_2_PRINCIPAL, USER_2_ID), TOKEN_ACCESS_TOKEN);
        });
    }

    @Test
    @WithMockUser(username = USER_2_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_private_succeeds() throws TableNotFoundException, RemoteUnavailableException,
            NotAllowedException, MetadataServiceException, StorageNotFoundException, MalformedException,
            StorageUnavailableException, DatabaseUnavailableException, QueryMalformedException,
            DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_2_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);

        /* test */
        tableEndpoint.importDataset(DATABASE_1_ID, TABLE_2_ID, request, jwtPrincipal(USER_2_PRINCIPAL, USER_2_ID), TOKEN_ACCESS_TOKEN);
    }

    @Test
    @WithMockUser(username = USER_2_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_privateForeign_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_1_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.importDataset(DATABASE_1_ID, TABLE_1_ID, request, jwtPrincipal(USER_2_PRINCIPAL, USER_2_ID), TOKEN_ACCESS_TOKEN);
        });
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    public void importDataset_privateReadAccess_fails() throws TableNotFoundException, RemoteUnavailableException,
            MetadataServiceException, DatabaseNotFoundException {
        final ImportDto request = ImportDto.builder()
                .header(true)
                .lineTermination("\\n")
                .location("deadbeef")
                .build();

        /* mock */
        DATABASE_1_CACHE.setTables(List.of(TABLE_2_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_1_ID))
                .thenReturn(DATABASE_1_CACHE);

        /* test */
        assertThrows(NotAllowedException.class, () -> {
            tableEndpoint.importDataset(DATABASE_1_ID, TABLE_2_ID, request, jwtPrincipal(USER_1_PRINCIPAL, USER_1_ID), TOKEN_ACCESS_TOKEN);
        });
    }


    static Stream<Arguments> blobOperations() {
        return Stream.of(at.ac.tuwien.ifs.dbrepo.core.entity.cache.ColumnType.BLOB,
                        at.ac.tuwien.ifs.dbrepo.core.entity.cache.ColumnType.TINYBLOB,
                        at.ac.tuwien.ifs.dbrepo.core.entity.cache.ColumnType.MEDIUMBLOB,
                        at.ac.tuwien.ifs.dbrepo.core.entity.cache.ColumnType.LONGBLOB)
                .flatMap(type -> Stream.of("insert", "update", "update-key", "delete")
                        .map(operation -> Arguments.of(type, operation)));
    }

    @ParameterizedTest
    @MethodSource("blobOperations")
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data", "delete-table-data"})
    void foreignBlobIsDeniedBeforeAnyWrite(at.ac.tuwien.ifs.dbrepo.core.entity.cache.ColumnType type,
                                          String operation) throws Exception {
        Table table = Table.builder().id(TABLE_8_ID).databaseId(DATABASE_3_ID)
                .ownedBy(USER_1_USERNAME).isPublic(true).internalName("mfcc")
                .columns(List.of(at.ac.tuwien.ifs.dbrepo.core.entity.cache.Column.builder()
                        .internalName("raw").columnType(type).build())).build();
        DATABASE_3_CACHE.setTables(List.of(table));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID)).thenReturn(DATABASE_3_CACHE);
        doThrow(new StorageNotFoundException("Upload not found")).when(storageService)
                .requireUploadOwner("foreign.csv", USER_1_ID.toString());
        var principal = jwtPrincipal(USER_1_PRINCIPAL, USER_1_ID);
        var blob = java.util.Map.<String, Object>of("raw", "foreign.csv");
        assertThrows(StorageNotFoundException.class, () -> {
            switch (operation) {
                case "insert" -> tableEndpoint.insertRawTuple(DATABASE_3_ID, TABLE_8_ID,
                        TupleDto.builder().data(blob).build(), principal);
                case "update" -> tableEndpoint.updateRawTuple(DATABASE_3_ID, TABLE_8_ID,
                        TupleUpdateDto.builder().data(blob).keys(java.util.Map.of()).build(), principal);
                case "update-key" -> tableEndpoint.updateRawTuple(DATABASE_3_ID, TABLE_8_ID,
                        TupleUpdateDto.builder().data(java.util.Map.of()).keys(blob).build(), principal);
                case "delete" -> tableEndpoint.deleteRawTuple(DATABASE_3_ID, TABLE_8_ID,
                        TupleDeleteDto.builder().keys(blob).build(), principal);
            }
        });
        verify(storageService).requireUploadOwner("foreign.csv", USER_1_ID.toString());
        verifyNoInteractions(tableService);
        verify(metadataServiceGateway).getDatabaseById(DATABASE_3_ID);
        verifyNoMoreInteractions(metadataServiceGateway);
    }

    @Test
    @WithMockUser(username = USER_1_USERNAME, authorities = {"insert-table-data"})
    void foreignCsvIsDeniedEvenForDatabaseWriter() throws Exception {
        DATABASE_3_CACHE.setTables(List.of(TABLE_8_CACHE));
        when(metadataServiceGateway.getDatabaseById(DATABASE_3_ID)).thenReturn(DATABASE_3_CACHE);
        doThrow(new StorageNotFoundException("Upload not found")).when(storageService)
                .requireUploadOwner("foreign.csv", USER_1_ID.toString());
        assertThrows(StorageNotFoundException.class, () -> tableEndpoint.importDataset(DATABASE_3_ID, TABLE_8_ID,
                ImportDto.builder().location("foreign.csv").header(true).separator(',').build(),
                jwtPrincipal(USER_1_PRINCIPAL, USER_1_ID), TOKEN_ACCESS_TOKEN));
        verifyNoInteractions(tableService);
        verify(metadataServiceGateway).getDatabaseById(DATABASE_3_ID);
        verifyNoMoreInteractions(metadataServiceGateway);
    }

}
