package at.ac.tuwien.ifs.dbrepo.service.impl;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.*;
import at.ac.tuwien.ifs.dbrepo.service.ReplicationActivationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.utility.DockerImageName;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.*;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Testcontainers
class TablePurgeMariaDbIntegrationTest {
    private static final String SCHEMA = "archived_purge_test";
    private static final String SITE = "https://local.example";
    private static final String PASSWORD = UUID.randomUUID().toString();
    @Container
    private static final MariaDBContainer<?> SQL = new MariaDBContainer<>(
            DockerImageName.parse("bitnamilegacy/mariadb:11.3.2").asCompatibleSubstituteFor("mariadb"))
            .withDatabaseName(SCHEMA).withUsername("root").withPassword(PASSWORD)
            .withEnv("MARIADB_DATABASE", SCHEMA).withEnv("MARIADB_ROOT_PASSWORD", PASSWORD).withUrlParam("sslMode", "disable");
    private final UUID operation = UUID.randomUUID();
    private final Database db = Database.builder().id(UUID.randomUUID()).internalName(SCHEMA)
            .container(at.ac.tuwien.ifs.dbrepo.core.entity.cache.Container.builder().host(SQL.getHost()).port(SQL.getMappedPort(3306)).username("root").password(PASSWORD)
                    .image(Image.builder().jdbcMethod("mariadb").build()).build()).build();
    private final Table target = table("sample");
    private final Table control = table("control");
    private final RestTemplate metadata = mock(RestTemplate.class);
    private final ReplicationActivationService gate = new ReplicationActivationService(null, metadata, null, "", SITE);
    private final TablePurgeService service = new TablePurgeService(gate, metadata, SITE);

    private Table table(String name) {
        return Table.builder().id(UUID.randomUUID()).databaseId(db.getId()).internalName(name)
                .archivedAt(Instant.now()).build();
    }

    private Connection sql() throws SQLException { return DriverManager.getConnection(SQL.getJdbcUrl(), "root", PASSWORD); }

    @BeforeEach
    void prepare() throws Exception {
        db.setTables(List.of(target, control));
        try (var c = sql(); var s = c.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + SCHEMA);
            s.execute("CREATE DATABASE " + SCHEMA);
            s.execute("USE " + SCHEMA);
            // The server and credentials belong to this test class.
            s.execute("DROP DATABASE IF EXISTS dbrepo_purge_internal");
            s.execute("CREATE TABLE sample (n INT PRIMARY KEY) ENGINE=InnoDB WITH SYSTEM VERSIONING");
            s.execute("INSERT INTO sample VALUES(42)");
            s.execute("UPDATE sample SET n=43");
            s.execute("CREATE TABLE control LIKE sample");
            s.execute("INSERT INTO control VALUES(7)");
            s.execute("CREATE TABLE qs_queries(id CHAR(36),creation_location VARCHAR(200),query TEXT,execution_context LONGTEXT)"
                    + " ENGINE=InnoDB WITH SYSTEM VERSIONING");
        }
        authorize(List.of());
    }

    private void authorize(List<UUID> subsets) throws SQLException {
        long generation = service.blockers(db, target).physicalId();
        when(metadata.getForObject("/api/v1/database/{db}/table/{table}/purge-authorization",
                TablePurgeService.Authorization.class, db.getId(), target.getId()))
                .thenReturn(new TablePurgeService.Authorization(operation, true, subsets, generation));
    }

    private UUID query(Table relation, boolean known) throws Exception {
        UUID id = UUID.randomUUID();
        try (var c = sql(); var s = c.prepareStatement("INSERT INTO qs_queries VALUES(?,?,?,?)")) {
            s.setString(1, id.toString());
            s.setString(2, SITE);
            s.setString(3, "SELECT n FROM " + relation.getInternalName());
            s.setString(4, known ? SubsetHistory.capture(c, db, SITE,
                    "SELECT n FROM " + relation.getInternalName(), Instant.now()).context() : null);
            s.executeUpdate();
        }
        return id;
    }

    @Test
    void purgeBindsAffectedSubsetsAndKeepsControlAndReplacementSafeOnReplay() throws Exception {
        UUID affected = query(target, true);
        UUID unrelated = query(control, true);
        assertEquals(Set.of(affected), service.subsets(db,target).affected());
        assertEquals(Set.of(unrelated), service.subsets(db,target).unrelated());
        assertEquals(List.of(), service.blockers(db, target).blockers());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.purge(db, target, operation)).getStatusCode());
        authorize(List.of(affected));
        service.purge(db,target,operation);
        try (var c = sql(); var s = c.createStatement()) {
            assertThrows(SQLException.class, () -> s.executeQuery("SELECT * FROM sample FOR SYSTEM_TIME ALL"));
            assertEquals(HttpStatus.GONE, assertThrows(ResponseStatusException.class,
                    () -> TablePurgeService.requireSubsetAvailable(c, affected)).getStatusCode());
            TablePurgeService.requireSubsetAvailable(c, unrelated);
            assertTrue(TablePurgeService.reserved(c, target.getId(), "sample"));
            assertFalse(TablePurgeService.reserved(c, control.getId(), "control"));
            try (var r = s.executeQuery("SELECT n FROM control")) { assertTrue(r.next()); assertEquals(7, r.getInt(1)); }
            s.execute("CREATE TABLE sample (other INT PRIMARY KEY) ENGINE=InnoDB WITH SYSTEM VERSIONING");
        }
        service.purge(db,target,operation);
        try (var c = sql(); var s = c.createStatement()) {
            assertTrue(s.execute("SELECT other FROM sample"));
            s.execute("UPDATE dbrepo_purge_internal.table_receipts SET complete=FALSE");
        }
        assertThrows(SQLException.class, () -> service.purge(db,target,operation));
        try (var c = sql(); var s = c.createStatement()) {
            assertTrue(s.execute("SELECT other FROM sample"));
            s.execute("DROP TABLE sample");
        }
        service.purge(db,target,operation);
    }

    @Test
    void blocksUnresolvedHistoryAndRetainedJournalBeforeDropping() throws Exception {
        UUID unresolved = query(target, false);
        try (var c = sql(); var s = c.createStatement()) {
            s.execute("DELETE FROM qs_queries");
            s.execute("CREATE TABLE tuple_replication_notification_outbox (table_id CHAR(36), payload TEXT)");
            s.execute("INSERT INTO tuple_replication_notification_outbox VALUES ('" + target.getId() + "','old value')");
        }
        assertEquals(Set.of(unresolved), service.subsets(db,target).unresolved());
        assertTrue(service.blockers(db,target).blockers().containsAll(List.of("subset_inventory","tuple_replication_notification_outbox")));
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.purge(db,target,operation)).getStatusCode());
        try (var c = sql(); var s = c.createStatement(); var r = s.executeQuery("SELECT COUNT(*) FROM sample FOR SYSTEM_TIME ALL")) {
            assertTrue(r.next());
            assertEquals(2, r.getLong(1));
            assertFalse(TablePurgeService.reserved(c,target.getId(),"sample"));
        }
    }

    @Test
    void refusesReplacementBetweenAuthorizationAndFirstAttempt() throws Exception {
        try (var c = sql(); var ddl = c.createStatement()) {
            ddl.execute("DROP TABLE sample");
            ddl.execute("CREATE TABLE sample(new_column INT) ENGINE=InnoDB WITH SYSTEM VERSIONING");
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> service.purge(db,target,operation)).getStatusCode());
            assertTrue(ddl.execute("SELECT new_column FROM sample"));
            assertFalse(TablePurgeService.reserved(c,target.getId(),"sample"));
        }
    }

    @Test
    void refusesResearchSchemaNameCollisionBeforeReceiptCreation() throws Exception {
        try (var c = sql(); var ddl = c.createStatement()) {
            ddl.execute("CREATE DATABASE dbrepo_purge_internal");
            ddl.execute("CREATE TABLE dbrepo_purge_internal.qs_queries (id INT) ENGINE=InnoDB");
            assertTrue(service.blockers(db,target).blockers().contains("private_schema_name_collision"));
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> service.purge(db,target,operation)).getStatusCode());
            assertThrows(SQLException.class, () -> ddl.executeQuery("SELECT * FROM dbrepo_purge_internal.table_receipts"));
        }
    }

    @Test
    void schemaWriterAndReadInFlightAreCheckedBeforeDrop() throws Exception {
        try (var c = sql(); var ddl = c.createStatement()) {
            ddl.execute("CREATE USER raw_writer");
            try {
                ddl.execute("GRANT CREATE ON archived_purge_test.* TO raw_writer");
                assertTrue(service.blockers(db,target).blockers().contains("direct_sql_writer_grants"));
                assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                        () -> service.purge(db,target,operation)).getStatusCode());
            } finally {
                ddl.execute("DROP USER raw_writer");
            }
        }
        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            java.util.concurrent.Future<?> pending;
            try (var read = gate.lockInventory(db, false)) {
                pending = executor.submit(() -> { service.purge(db,target,operation); return null; });
                assertThrows(java.util.concurrent.TimeoutException.class,
                        () -> pending.get(500,java.util.concurrent.TimeUnit.MILLISECONDS));
                query(target, true);
            }
            // The previously authorized empty affected set can no longer be used.
            var changed = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> pending.get(15,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(HttpStatus.CONFLICT, ((ResponseStatusException)changed.getCause()).getStatusCode());
        }
    }

    @Test
    void rejectsUncommittedOrMismatchedOperation() {
        var error = assertThrows(ResponseStatusException.class, () -> service.purge(db,target,UUID.randomUUID()));
        assertEquals(HttpStatus.FORBIDDEN,error.getStatusCode());
    }
}
