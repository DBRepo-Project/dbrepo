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
    void coordinatedPurgeFencesBeforeErasureAndReplaysAcrossRedactedJournalEntries() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var journal = new at.ac.tuwien.ifs.dbrepo.service.outbox.TupleReplicationOutboxServiceMariaDbImpl(mapper);
        UUID originDb = UUID.randomUUID(), originTable = UUID.randomUUID(), affected = UUID.randomUUID();
        String origin = "https://peer.example";
        target.setReplicaUrls(java.util.Map.of(origin, originTable));
        db.setReplicaUrls(java.util.Map.of(origin, originDb));
        var snapshots = new at.ac.tuwien.ifs.dbrepo.service.HistorySnapshotService(journal, SITE);
        org.springframework.test.util.ReflectionTestUtils.setField(snapshots, "inventoryLocks", gate);
        snapshots.targetCheckpoint(db, target);
        UUID targetSnapshot = UUID.randomUUID();
        try (var c = sql(); var ddl = c.createStatement()) {
            var context = new SubsetHistory.Execution(2, "source_schema", originDb, 0,
                    java.util.Map.of("sample", new SubsetHistory.Binding(originTable, false,
                            new SubsetHistory.Proof(0, "0".repeat(64)))), java.util.Map.of());
            try (var q = c.prepareStatement("INSERT INTO qs_queries VALUES(?,?,?,?)")) {
                q.setString(1, affected.toString());
                q.setString(2, origin);
                q.setString(3, "SELECT n FROM source_schema.sample");
                q.setString(4, mapper.writeValueAsString(context));
                q.executeUpdate();
            }
            journal.ensureTableExists(c);
            c.setAutoCommit(false);
            for (Table t : List.of(target, control, target)) {
                journal.enqueue(c, db, t, org.springframework.http.HttpMethod.POST,
                        at.ac.tuwien.ifs.dbrepo.core.api.replication.DataReplicationDto.builder().build());
            }
            c.commit();
            c.setAutoCommit(true);
            ddl.execute("UPDATE tuple_replication_notification_outbox SET last_error='retained secret'");
            ddl.execute("CREATE TABLE tuple_replication_inbox (table_id CHAR(36), payload TEXT) ENGINE=InnoDB");
            ddl.execute("CREATE TABLE dbrepo_replication_ddl (object_name VARCHAR(64) PRIMARY KEY, payload_hash CHAR(64)) ENGINE=InnoDB");
            ddl.execute("INSERT INTO dbrepo_replication_ddl VALUES ('',REPEAT('0',64)),('sample',REPEAT('1',64)),('control',REPEAT('2',64))");
            for (Table relation : List.of(target, control)) {
                UUID snapshot = relation == target ? targetSnapshot : UUID.randomUUID();
                ddl.execute("INSERT INTO replication_history_snapshots(snapshot_id,table_id,role,status,manifest_digest)"
                        + " VALUES('" + snapshot + "','" + relation.getId() + "','IMPORT','STAGING',REPEAT('0',64))");
                ddl.execute("INSERT INTO replication_history_chunks VALUES('" + snapshot + "',0,REPEAT('0',64),'history value')");
                ddl.execute("INSERT INTO replication_history_current_keys VALUES('" + snapshot + "','current key',0,0)");
                ddl.execute("INSERT INTO tuple_replication_inbox VALUES('" + relation.getId() + "','old inbox value')");
            }
            ddl.execute("INSERT INTO tuple_replication_timestamps (site_url,database_id,table_id,replication_id,row_start)"
                    + " VALUES('" + origin + "','" + originDb + "','" + originTable + "','key',NOW(6))");
            ddl.execute("SET SESSION system_versioning_alter_history=KEEP");
            ddl.execute("ALTER TABLE sample ADD COLUMN replication_key VARCHAR(36) NOT NULL DEFAULT 'retained secret'");
            TupleVersionHistory.prepareImported(c, target);
            ddl.execute("INSERT INTO " + TupleVersionHistory.importedName(target) + " (n,replication_key) VALUES (9,'retained secret')");
        }
        assertEquals(Set.of(affected), service.subsets(db,target,true).affected());
        var physical = service.blockers(db,target,true);
        assertEquals(List.of(), physical.blockers());
        when(metadata.getForObject("/api/v1/database/{db}/table/{table}/purge-authorization",
                TablePurgeService.Authorization.class, db.getId(), target.getId()))
                .thenReturn(new TablePurgeService.Authorization(operation, true, List.of(affected), physical.physicalId(), true, "sample"));
        for (var phase : List.of(TablePurgeService.Phase.COMMIT, TablePurgeService.Phase.PREPARE)) {
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> service.purge(db,target,operation,phase)).getStatusCode());
        }
        when(metadata.getForObject("/api/v1/database/{db}/table/{table}/purge-authorization",
                TablePurgeService.Authorization.class, db.getId(), target.getId()))
                .thenReturn(new TablePurgeService.Authorization(operation, false, List.of(affected), physical.physicalId(), true, "sample"));
        service.purge(db,target,operation,TablePurgeService.Phase.PREPARE);
        service.purge(db,target,operation,TablePurgeService.Phase.PREPARE);
        try (var c = sql(); var ddl = c.createStatement()) {
            assertTrue(TablePurgeService.reserved(c, target.getId(), "sample"));
            assertFalse(TablePurgeService.completed(c, target.getId(), "sample"));
            assertTrue(TablePurgeService.reserved(c, originTable, null));
            try (var staleWrite = gate.lockInventory(db, false)) {
                assertThrows(ResponseStatusException.class, () -> staleWrite.requireAvailable(originTable, null));
                staleWrite.requireAvailable(control.getId(), "control");
            }
            assertTrue(ddl.execute("SELECT n FROM sample"));
            assertTrue(ddl.execute("SELECT replication_key FROM " + TupleVersionHistory.importedName(target)));
        }
        var delayedChunk = new at.ac.tuwien.ifs.dbrepo.core.api.replication.HistorySnapshotDto.Chunk(targetSnapshot, 0, "", new byte[0]);
        assertEquals(HttpStatus.GONE, assertThrows(ResponseStatusException.class,
                () -> snapshots.putChunk(db, targetSnapshot, delayedChunk)).getStatusCode());
        assertEquals(HttpStatus.GONE, assertThrows(ResponseStatusException.class,
                () -> snapshots.verifyImport(db, target, targetSnapshot)).getStatusCode());
        assertThrows(ResponseStatusException.class, () -> service.purge(db,target,operation,TablePurgeService.Phase.COMMIT));
        when(metadata.getForObject("/api/v1/database/{db}/table/{table}/purge-authorization",
                TablePurgeService.Authorization.class, db.getId(), target.getId()))
                .thenReturn(new TablePurgeService.Authorization(operation, true, List.of(affected), physical.physicalId(), true, "sample"));
        service.purge(db,target,operation,TablePurgeService.Phase.COMMIT);
        service.purge(db,target,operation,TablePurgeService.Phase.COMMIT);
        try (var c = sql(); var ddl = c.createStatement()) {
            assertTrue(TablePurgeService.completed(c, target.getId(), "sample"));
            assertThrows(SQLException.class, () -> ddl.executeQuery("SELECT * FROM sample"));
            assertThrows(SQLException.class, () -> ddl.executeQuery("SELECT * FROM " + TupleVersionHistory.importedName(target)));
            for (String shared : List.of("replication_history_chunks", "replication_history_snapshots",
                    "replication_history_current_keys", "tuple_replication_inbox")) {
                try (var rows = ddl.executeQuery("SELECT COUNT(*) FROM " + shared)) {
                    assertTrue(rows.next());
                    assertEquals(1, rows.getLong(1));
                }
            }
            try (var rows = ddl.executeQuery("SELECT COUNT(*) FROM tuple_replication_timestamps")) {
                assertTrue(rows.next());
                assertEquals(0,rows.getLong(1));
            }
            try (var rows = ddl.executeQuery("SELECT object_name FROM dbrepo_replication_ddl ORDER BY object_name")) {
                assertTrue(rows.next());
                assertEquals("", rows.getString(1));
                assertTrue(rows.next());
                assertEquals("control", rows.getString(1));
                assertFalse(rows.next());
            }
            var entries = journal.readRange(c, 0, 3, 10);
            assertEquals(List.of("PURGED","POST","PURGED"), entries.stream().map(e -> e.method().name()).toList());
            var redacted = mapper.readTree(entries.getFirst().payloadJson());
            assertEquals(4, redacted.size());
            assertEquals(target.getId().toString(), redacted.path("table").path("id").asText());
            assertEquals(1, redacted.path("eventSequence").asLong());
            assertTrue(ddl.execute("SELECT n FROM control"));
        }
        var page = new ReplicationJournalService(journal, mapper).read(db, 0, 3L, 3);
        assertEquals(List.of("PURGED","POST","PURGED"), page.events().stream().map(e -> e.method()).toList());
        assertNull(page.events().getFirst().payload().getTuple());
        assertEquals(3L, page.nextAfter());
    }

    @Test
    void bootstrapRequiresCommittedMatchingNameAndRefusesAnExistingPhysicalTable() throws Exception {
        UUID absent = UUID.randomUUID(), affected = UUID.randomUUID();
        when(metadata.getForObject("/api/v1/database/{db}/table/{table}/purge-authorization",
                TablePurgeService.Authorization.class, db.getId(), absent))
                .thenReturn(new TablePurgeService.Authorization(operation, true, List.of(affected), 123L, true, "never_materialized"));
        assertThrows(ResponseStatusException.class, () -> service.bootstrap(db, absent, operation, "never_materialized"));
        when(metadata.getForObject("/api/v1/database/{db}/table/{table}/purge-authorization",
                TablePurgeService.Authorization.class, db.getId(), absent))
                .thenReturn(new TablePurgeService.Authorization(operation, true, List.of(affected), null, false, "never_materialized"));
        assertThrows(ResponseStatusException.class, () -> service.bootstrap(db, absent, operation, "sample"));
        service.bootstrap(db, absent, operation, "never_materialized");
        service.bootstrap(db, absent, operation, "never_materialized");
        try (var c = sql()) {
            assertTrue(TablePurgeService.completed(c, absent, "never_materialized"));
            assertThrows(ResponseStatusException.class, () -> TablePurgeService.requireSubsetAvailable(c, affected));
            assertFalse(TablePurgeService.reserved(c, control.getId(), "control"));
        }
    }

    @Test
    void databaseCreationInstallsVerifiedTombstonesBeforeTablesAndSubsets() throws Exception {
        UUID originDb = UUID.randomUUID(), originTable = UUID.randomUUID(), subset = UUID.randomUUID(), container = UUID.randomUUID();
        String origin = "https://origin.example";
        UUID replica = at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicationCreation.localId(
                "DATABASE", container, origin, originDb, SITE);
        String schema = at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicationCreation.databaseName(replica);
        var item = new at.ac.tuwien.ifs.dbrepo.core.api.replication.PurgeBootstrapStorageDto(
                operation, originDb, originTable, replica, "sample", Set.of(subset));
        var request = at.ac.tuwien.ifs.dbrepo.core.api.database.internal.CreateDatabaseDto.builder()
                .containerId(container).internalName(schema).creationLocation(origin)
                .replicaUrls(java.util.Map.of(origin, originDb)).purgeTombstones(List.of(item)).build();
        var creation = new DatabaseServiceMariaDbImpl(null);
        org.springframework.test.util.ReflectionTestUtils.setField(creation, "baseUrl", SITE);
        assertEquals(replica, creation.create(db.getContainer(), request).getId());
        creation.create(db.getContainer(), request);
        try (var c = sql()) {
            c.setCatalog(schema);
            assertTrue(TablePurgeService.completed(c, originTable, "sample"));
            assertThrows(ResponseStatusException.class, () -> TablePurgeService.requireSubsetAvailable(c, subset));
            assertFalse(TablePurgeService.reserved(c, control.getId(), "control"));
        }
    }

    @Test
    void reconcilesOnlyVerifiedLegacyTechnicalGrantsOnMappedReplica() throws Exception {
        String origin = "https://origin.example";
        String user = "replication";
        UUID container = UUID.randomUUID(), originDb = UUID.randomUUID();
        UUID replica = at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicationCreation.localId(
                "DATABASE", container, origin, originDb, SITE);
        String schema = at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicationCreation.databaseName(replica);
        String legacy = "SELECT, CREATE, CREATE VIEW, CREATE ROUTINE, CREATE TEMPORARY TABLES, LOCK TABLES, INDEX, TRIGGER, INSERT, UPDATE, DELETE";
        db.getContainer().setId(container);
        db.setId(replica);
        db.setInternalName(schema);
        db.setCreationLocation(origin);
        db.setReplicaUrls(java.util.Map.of(origin, originDb));
        db.setOwnedBy("mapped_human");
        db.setAccesses(List.of(DatabaseAccess.builder().username(user).type(AccessType.WRITE_ALL).build()));
        target.setDatabaseId(replica);
        target.setCreationLocation(origin);
        target.setReplicaUrls(java.util.Map.of(origin, UUID.randomUUID()));
        db.setTables(List.of(target));
        try (var c = sql(); var ddl = c.createStatement()) {
            ReplicaDdl.createDatabase(c, schema, replica.toString());
            c.setCatalog(schema);
            ddl.execute("CREATE TABLE sample (n INT PRIMARY KEY) ENGINE=InnoDB WITH SYSTEM VERSIONING");
            ddl.execute("INSERT INTO sample VALUES(42)");
            ddl.execute("CREATE TABLE qs_queries(id CHAR(36),creation_location VARCHAR(200),query TEXT,execution_context LONGTEXT)"
                    + " ENGINE=InnoDB WITH SYSTEM VERSIONING");
            ddl.execute("CREATE USER replication@'%' IDENTIFIED BY '" + PASSWORD + "'");
            try {
                var access = new AccessServiceMariaDbImpl(org.mapstruct.factory.Mappers.getMapper(at.ac.tuwien.ifs.dbrepo.mapper.MariaDbMapper.class));
                org.springframework.test.util.ReflectionTestUtils.setField(access, "baseUrl", SITE);
                org.springframework.test.util.ReflectionTestUtils.setField(access, "replicationUsername", user);
                org.springframework.test.util.ReflectionTestUtils.setField(access, "grantDefaultWrite", legacy);
                access.create(db, User.builder().username(user).password(PASSWORD).build(),
                        at.ac.tuwien.ifs.dbrepo.core.api.database.AccessTypeDto.WRITE_ALL);
                assertEquals(ReplicaPurgeGrants.Grant.READER, ReplicaPurgeGrants.inspect(c, db, SITE, user));
                ddl.execute("GRANT " + legacy + " ON `" + schema + "`.* TO replication@'%'");
                ddl.execute("GRANT SELECT, INSERT ON `" + SCHEMA + "`.* TO replication@'%'");
                var inventory = service.blockers(db, target, true);
                assertEquals(List.of(ReplicaPurgeGrants.MANAGED), inventory.blockers());
                ddl.execute("GRANT ALTER ON `" + schema + "`.* TO replication@'%'");
                assertTrue(service.blockers(db, target, true).blockers().contains("direct_sql_writer_grants"));
                ddl.execute("REVOKE ALTER ON `" + schema + "`.* FROM replication@'%'");
                ddl.execute("GRANT PROCESS ON *.* TO replication@'%'");
                assertTrue(service.blockers(db, target, true).blockers().contains("direct_sql_writer_grants"));
                ddl.execute("REVOKE PROCESS ON *.* FROM replication@'%'");
                when(metadata.getForObject("/api/v1/database/{db}/table/{table}/purge-authorization",
                        TablePurgeService.Authorization.class, replica, target.getId()))
                        .thenReturn(new TablePurgeService.Authorization(operation, false, List.of(), inventory.physicalId(), true, "sample"));
                try (var stale = DriverManager.getConnection(SQL.getJdbcUrl(), user, PASSWORD)) {
                    assertThrows(SQLException.class, () -> service.purge(db,target,operation,TablePurgeService.Phase.PREPARE));
                    assertEquals(ReplicaPurgeGrants.Grant.LEGACY_WRITER, ReplicaPurgeGrants.inspect(c, db, SITE, user));
                    stale.setCatalog(schema);
                    assertThrows(ResponseStatusException.class, () -> service.purge(db,target,UUID.randomUUID(),TablePurgeService.Phase.PREPARE));
                    try (var write = stale.createStatement()) { write.execute("INSERT INTO sample VALUES(99)"); }
                    service.purge(db,target,operation,TablePurgeService.Phase.PREPARE);
                    assertThrows(SQLException.class, () -> stale.createStatement().execute("SELECT 1"));
                }
                try (var fresh = DriverManager.getConnection(SQL.getJdbcUrl(), user, PASSWORD); var sql = fresh.createStatement()) {
                    sql.execute("INSERT INTO control VALUES(99)");
                    fresh.setCatalog(schema);
                    assertTrue(sql.execute("SELECT n FROM sample"));
                    assertThrows(SQLException.class, () -> sql.execute("INSERT INTO sample VALUES(100)"));
                }
                assertEquals(List.of(), service.blockers(db, target, true).blockers());
            } finally { ddl.execute("DROP USER replication@'%'"); }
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
