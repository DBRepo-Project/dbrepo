package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.config.JacksonConfig;
import at.ac.tuwien.ifs.dbrepo.core.api.database.DatabaseDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TableDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TupleWithTimestampsDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.DataReplicationDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.HistorySnapshotDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.*;
import at.ac.tuwien.ifs.dbrepo.core.exception.TableMalformedException;
import at.ac.tuwien.ifs.dbrepo.mapper.MariaDbMapper;
import at.ac.tuwien.ifs.dbrepo.service.impl.ReplicationInboxService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mapstruct.factory.Mappers;
import org.springframework.http.HttpMethod;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@EnabledIfEnvironmentVariable(named = "REPLICA_SQL_TEST_PORT", matches = "[0-9]+")
class ReplicationInboxIntegrationTest {
    private final String url = "jdbc:mariadb://127.0.0.1:" + System.getenv("REPLICA_SQL_TEST_PORT");
    private final String password = System.getenv("REPLICA_SQL_TEST_PASSWORD");
    private final com.fasterxml.jackson.databind.ObjectMapper json = new JacksonConfig().objectMapper();
    private final ReplicationInboxService receiver = new ReplicationInboxService(Mappers.getMapper(MariaDbMapper.class),
            json, "https://replica.example");
    private Database database;
    private Table table;
    private UUID sourceDatabase;
    private UUID sourceTable;

    @BeforeEach
    void setup() throws Exception {
        sourceDatabase = UUID.randomUUID();
        sourceTable = UUID.randomUUID();
        database = Database.builder().id(UUID.randomUUID()).internalName("replication_inbox_test")
                .creationLocation("https://origin.example")
                .container(Container.builder().host("127.0.0.1")
                        .port(Integer.valueOf(System.getenv("REPLICA_SQL_TEST_PORT")))
                        .username("root").password(password).image(Image.builder().jdbcMethod("mariadb").build()).build())
                .build();
        table = Table.builder().id(UUID.randomUUID()).internalName("samples")
                .creationLocation("https://origin.example")
                .columns(List.of(Column.builder().internalName("replication_key").columnType(ColumnType.VARCHAR).build(),
                        Column.builder().internalName("sample_value").columnType(ColumnType.DECIMAL).build(),
                        Column.builder().internalName("data_blob").columnType(ColumnType.BLOB).build())).build();
        try (Connection root = DriverManager.getConnection(url + "?sslMode=disable", "root", password)) {
            root.createStatement().execute("DROP DATABASE IF EXISTS replication_inbox_test");
            root.createStatement().execute("CREATE DATABASE replication_inbox_test");
            root.createStatement().execute("CREATE TABLE replication_inbox_test.samples "
                    + "(replication_key VARCHAR(36) PRIMARY KEY, sample_value DECIMAL(38,16), data_blob LONGBLOB) "
                    + "WITH SYSTEM VERSIONING");
        }
    }

    @Test
    void lostAcknowledgementReturnsOriginalReceiptWithoutNewVersion() throws Exception {
        final var insert = event(1, "a", "1");
        final var first = apply(insert, HttpMethod.POST);
        apply(event(2, "a", "2"), HttpMethod.PUT);
        insert.getDatabase().setReplicaUrls(Map.of("https://another.example", UUID.randomUUID(),
                "https://replica.example", database.getId()));
        final var duplicate = apply(insert, HttpMethod.POST);
        assertEquals(json.valueToTree(first), json.valueToTree(duplicate));
        assertEquals(2, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(2, count("tuple_replication_inbox"));
        assertEquals(1, count("samples WHERE sample_value = 2"));
    }

    @Test
    void nonTransactionalReceiptTableIsRejectedBeforeMutation() throws Exception {
        apply(event(1, "a", "1"), HttpMethod.POST);
        try (Connection root = connection()) {
            root.createStatement().execute("ALTER TABLE tuple_replication_inbox ENGINE=MyISAM");
        }
        assertThrows(SQLException.class, () -> apply(event(2, "a", "2"), HttpMethod.PUT));
        assertEquals(1, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(1, count("tuple_replication_inbox"));
    }

    @Test
    void reversedDeliveryKeepsNewestVersionAndRetainsOlderPayload() throws Exception {
        apply(event(3, "a", "3"), HttpMethod.PUT);
        final var stale = apply(event(1, "a", "1"), HttpMethod.POST);
        assertFalse(stale.getApplied());
        assertNull(stale.getInsertedAt());
        assertEquals(1, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(1, count("samples WHERE sample_value = 3"));
        assertEquals(2, count("tuple_replication_inbox"));
    }

    @Test
    void aRegressedSqlClockCannotDestroyThePreviousNativeVersion() throws Exception {
        try (var connection = connection()) {
            connection.createStatement().execute("SET timestamp=UNIX_TIMESTAMP()+3600");
            connection.createStatement().execute("INSERT INTO samples VALUES ('future', 1, NULL)");
        }
        assertThrows(SQLException.class, () -> apply(event(1, "future", "2"), HttpMethod.PUT));
        assertThrows(SQLException.class, () -> apply(event(2, "future", "1"), HttpMethod.DELETE));
        assertEquals(1, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(1, count("samples WHERE sample_value=1"));
        assertEquals(0, count("tuple_replication_inbox"));
    }

    @Test
    void deleteBeforeInsertCreatesDurableTombstone() throws Exception {
        final var deletion = event(3, "a", "2");
        assertFalse(apply(deletion, HttpMethod.DELETE).getApplied());
        assertFalse(apply(event(1, "a", "1"), HttpMethod.POST).getApplied());
        assertFalse(apply(event(2, "a", "2"), HttpMethod.PUT).getApplied());
        assertFalse(apply(deletion, HttpMethod.DELETE).getApplied());
        assertEquals(0, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(3, count("tuple_replication_inbox"));
        apply(event(4, "a", "4"), HttpMethod.POST);
        assertEquals(1, count("samples WHERE sample_value = 4"));
    }

    @Test
    void snapshotBoundaryAlsoFencesLateEventsForPreviouslyUnknownKeys() throws Exception {
        apply(event(1, "a", "1"), HttpMethod.POST);
        try (var connection = connection()) {
            connection.createStatement().execute("UPDATE tuple_replication_table_heads SET event_sequence=5");
        }
        assertFalse(apply(event(2, "absent-from-baseline", "2"), HttpMethod.POST).getApplied());
        assertFalse(apply(event(5, "another-absent-key", "5"), HttpMethod.PUT).getApplied());
        assertEquals(1, count("samples"));
        assertEquals(3, count("tuple_replication_inbox"));
        assertTrue(apply(event(6, "absent-from-baseline", "6"), HttpMethod.POST).getApplied());
        assertEquals(2, count("samples"));
    }

    @Test
    void snapshotReplacesAMissedDeleteWhenTheSourceReusesThePrimaryKey() throws Exception {
        try (var connection = connection()) {
            connection.createStatement().execute("SET SESSION system_versioning_alter_history=KEEP");
            connection.createStatement().execute("ALTER TABLE samples DROP PRIMARY KEY, "
                    + "ADD PRIMARY KEY (sample_value), ADD UNIQUE (replication_key)");
        }
        apply(event(1, "A", "7"), HttpMethod.POST);
        final UUID id = UUID.randomUUID();
        final var snapshots = snapshot(id, 3, Map.of("B", "7"));

        receiver.reconcile(database, table, id, snapshots);
        receiver.reconcile(database, table, id, snapshots);
        assertEquals(1, count("samples WHERE sample_value=7 AND replication_key='B'"));
        assertEquals(1, count("samples FOR SYSTEM_TIME ALL WHERE replication_key='A'"));
        assertEquals(2, count("samples FOR SYSTEM_TIME ALL"));
    }

    @Test
    void snapshotReconcilesCurrentRowsWithoutRewritingNewerEventsOrNativeHistory() throws Exception {
        apply(event(1, "a", "1"), HttpMethod.POST);
        apply(event(2, "removed", "2"), HttpMethod.POST);
        apply(event(11, "newer", "11"), HttpMethod.POST);
        final UUID snapshot = UUID.randomUUID();
        final HistorySnapshotService snapshots = snapshot(snapshot, 10, Map.of("a", "2", "missing", "3", "newer", "3"));

        assertTrue(receiver.reconcile(database, table, snapshot, snapshots).currentReconciled());
        assertEquals(3, count("samples"));
        assertEquals(1, count("samples WHERE replication_key='a' AND sample_value=2"));
        assertEquals(1, count("samples WHERE replication_key='newer' AND sample_value=11"));
        assertEquals(1, count("samples WHERE replication_key='missing' AND sample_value=3"));
        assertEquals(5, count("samples FOR SYSTEM_TIME ALL"));
        receiver.reconcile(database, table, snapshot, snapshots);
        assertEquals(5, count("samples FOR SYSTEM_TIME ALL"));
        assertFalse(apply(event(3, "removed", "3"), HttpMethod.POST).getApplied());
        assertEquals(0, count("samples WHERE replication_key='removed'"));
    }

    @Test
    void failedSnapshotFencePublicationRollsBackEveryCurrentRowMutation() throws Exception {
        apply(event(1, "a", "1"), HttpMethod.POST);
        apply(event(2, "removed", "2"), HttpMethod.POST);
        try (var connection = connection()) {
            connection.createStatement().execute("CREATE TRIGGER fail_snapshot BEFORE UPDATE ON tuple_replication_table_heads "
                    + "FOR EACH ROW BEGIN IF NEW.event_sequence <> OLD.event_sequence THEN "
                    + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='injected snapshot fence failure'; END IF; END");
        }
        final UUID snapshot = UUID.randomUUID();
        assertThrows(SQLException.class, () -> receiver.reconcile(database, table, snapshot,
                snapshot(snapshot, 10, Map.of("a", "2", "missing", "3"))));
        assertEquals(2, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(1, count("samples WHERE replication_key='a' AND sample_value=1"));
        assertEquals(1, count("samples WHERE replication_key='removed'"));
        assertEquals(0, count("tuple_replication_table_heads WHERE event_sequence<>0"));
    }

    @Test
    void restoreWitnessIncludesNewerReceivedEventsEvenBeforeTheFirstSnapshot() throws Exception {
        final var event = event(12, "a", "12");
        apply(event, HttpMethod.POST);
        final HistorySnapshotService snapshots = mock(HistorySnapshotService.class);
        var checkpoint = receiver.checkpoint(database, table, snapshots);
        assertEquals(12, checkpoint.boundary());
        assertEquals(event.getEventId(), checkpoint.eventId());
        assertNull(checkpoint.epoch());
        final UUID epoch = UUID.randomUUID();
        when(snapshots.targetCheckpoint(database, table)).thenReturn(new HistorySnapshotDto.Checkpoint(epoch, 10, UUID.randomUUID()));
        assertEquals(epoch, receiver.checkpoint(database, table, snapshots).epoch());
        when(snapshots.targetCheckpoint(database, table)).thenReturn(new HistorySnapshotDto.Checkpoint(epoch, 12, UUID.randomUUID()));
        assertThrows(SQLException.class, () -> receiver.checkpoint(database, table, snapshots));
    }

    private HistorySnapshotService snapshot(UUID id, long boundary, Map<String, String> values) throws Exception {
        final HistorySnapshotService snapshots = mock(HistorySnapshotService.class);
        final List<HistorySnapshotDto.Column> columns = List.of(
                new HistorySnapshotDto.Column("replication_key", java.sql.Types.VARCHAR, "VARCHAR", 36, 0, false, false, "utf8mb4_bin"),
                new HistorySnapshotDto.Column("sample_value", java.sql.Types.DECIMAL, "DECIMAL", 38, 16, true, true, null),
                new HistorySnapshotDto.Column("data_blob", java.sql.Types.BLOB, "LONGBLOB", 0, 0, true, false, null));
        final var rows = values.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry ->
                new HistorySnapshotDto.Row(entry.getKey(), "2026-01-01 00:00:00.000001", "2038-01-19 03:14:07.999999", true,
                        java.util.Arrays.asList(entry.getKey(), entry.getValue(), null))).toList();
        final byte[] payload = HistorySnapshotCodec.encode(rows);
        final var chunk = new HistorySnapshotDto.Chunk(id, 0, HistorySnapshotCodec.sha256(payload), payload);
        final var manifest = new HistorySnapshotDto.Manifest(1, id, "https://origin.example", sourceDatabase, sourceTable,
                UUID.randomUUID(), boundary, UUID.randomUUID(), 0, null, columns, 256, 4194304, 1,
                rows.size(), rows.size(), "history", "keys");
        final var envelope = new HistorySnapshotDto.Envelope(manifest, "manifest");
        final var keys = java.util.stream.IntStream.range(0, rows.size())
                .mapToObj(index -> new HistorySnapshotDto.CurrentKey(rows.get(index).replicationKey(), 0, index)).toList();
        when(snapshots.readCurrentKeys(any(), eq(id), any(), anyInt())).thenReturn(List.of());
        when(snapshots.readCurrentKeys(any(), eq(id), isNull(), anyInt())).thenReturn(keys);
        when(snapshots.readChunk(any(Connection.class), eq(id), eq(0L))).thenReturn(chunk);
        when(snapshots.containsCurrentKey(any(), eq(id), anyString())).thenAnswer(call -> values.containsKey(call.getArgument(2)));
        when(snapshots.reconcileImport(eq(database), eq(table), eq(id), any())).thenAnswer(call -> {
            try (var connection = connection()) {
                connection.createStatement().execute("SET time_zone='+00:00'");
                connection.setAutoCommit(false);
                try {
                    ((HistorySnapshotService.SnapshotReconciler) call.getArgument(3)).apply(connection, database, table, envelope);
                    connection.commit();
                    return new HistorySnapshotDto.Receipt(id, table.getId(), "RECONCILED", boundary, 0, "manifest", true, true);
                } catch (Exception failure) {
                    connection.rollback();
                    throw failure;
                }
            }
        });
        return snapshots;
    }

    @Test
    void deleteReceiptRetainsOriginalMicrosecondIntervalAcrossRetries() throws Exception {
        apply(event(1, "a", "1"), HttpMethod.POST);
        apply(event(2, "a", "2"), HttpMethod.PUT);
        final var deletion = event(3, "a", "2");
        final var receipt = apply(deletion, HttpMethod.DELETE);
        assertTrue(receipt.getApplied());
        assertNotNull(receipt.getDeletedAt());
        assertTrue(receipt.getDeletedAt().isAfter(receipt.getInsertedAt()));
        assertEquals(json.valueToTree(receipt), json.valueToTree(apply(deletion, HttpMethod.DELETE)));
        assertEquals(0, count("samples"));
        assertEquals(2, count("samples FOR SYSTEM_TIME ALL"));
    }

    @Test
    void failedReceiptWriteRollsBackMutationAndOrderingFence() throws Exception {
        apply(event(1, "a", "1"), HttpMethod.POST);
        try (Connection connection = connection()) {
            connection.createStatement().execute("CREATE TRIGGER fail_receipt BEFORE INSERT ON tuple_replication_inbox "
                    + "FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'injected receipt failure'");
        }
        final var update = event(2, "a", "2");
        assertThrows(SQLException.class, () -> apply(update, HttpMethod.PUT));
        assertEquals(1, count("samples WHERE sample_value = 1"));
        assertEquals(1, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(1, count("tuple_replication_heads WHERE event_sequence = 1"));
        try (Connection connection = connection()) {
            connection.createStatement().execute("DROP TRIGGER fail_receipt");
        }
        assertTrue(apply(update, HttpMethod.PUT).getApplied());
    }

    @Test
    void identityReuseWithDifferentContentIsRejected() throws Exception {
        final var insert = event(1, "a", "1");
        apply(insert, HttpMethod.POST);
        insert.getTuple().getData().put("sample_value", new BigDecimal("2"));
        assertThrows(TableMalformedException.class, () -> apply(insert, HttpMethod.POST));
        assertEquals(1, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(1, count("samples WHERE sample_value = 1"));
    }

    @Test
    void differentEventWithSameSourceSequenceIsRejected() throws Exception {
        apply(event(1, "a", "1"), HttpMethod.POST);
        assertThrows(TableMalformedException.class, () -> apply(event(1, "a", "2"), HttpMethod.PUT));
        assertThrows(SQLException.class, () -> apply(event(1, "b", "2"), HttpMethod.POST));
        assertEquals(1, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(1, count("tuple_replication_heads"));
    }

    @Test
    void concurrentDuplicateRequestsCommitOnlyOnce() throws Exception {
        final var event = event(1, "a", "1");
        final var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            final var first = executor.submit(() -> { start.await(); return apply(event, HttpMethod.POST); });
            final var second = executor.submit(() -> { start.await(); return apply(event, HttpMethod.POST); });
            start.countDown();
            assertEquals(json.valueToTree(first.get(30, TimeUnit.SECONDS)), json.valueToTree(second.get(30, TimeUnit.SECONDS)));
        }
        assertEquals(1, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(1, count("tuple_replication_inbox"));
    }

    @Test
    void legacyReceiptsRecoverDistinctVersionsEvenWhenTheirValuesAreEqual() throws Exception {
        final var first = event(1, "a", "10");
        final var second = event(2, "a", "10");
        final var original = apply(first, HttpMethod.POST);
        final var updated = apply(second, HttpMethod.PUT);
        try (var c = connection(); var s = c.createStatement()) {
            s.execute("DELETE FROM tuple_replication_versions");
            s.execute("DELETE FROM tuple_replication_timestamps");
            s.execute("UPDATE tuple_replication_inbox SET receipt=JSON_SET(JSON_REMOVE(receipt,'$.masterSiteTs','$.visibilityStart','$.visibilityEnd'),'$.versionId',event_id),"
                    + "payload=JSON_SET(JSON_REMOVE(payload,'$.tuple.masterSiteTs','$.tuple.visibilityStart','$.tuple.visibilityEnd'),'$.tuple.versionId',event_id)");
            c.setAutoCommit(false);
            at.ac.tuwien.ifs.dbrepo.service.impl.TupleVersionHistory.backfillLocal(c,"https://replica.example",database.getId(),table,false);
            assertEquals(first.getTuple().getInsertedAt(),at.ac.tuwien.ifs.dbrepo.service.impl.TupleVersionHistory.findVersion(c,table.getId(),"a",original.getInsertedAt()));
            assertEquals(second.getTuple().getInsertedAt(),at.ac.tuwien.ifs.dbrepo.service.impl.TupleVersionHistory.findVersion(c,table.getId(),"a",updated.getInsertedAt()));
            c.commit();
        }
        assertEquals(first.getTuple().getInsertedAt(),apply(first,HttpMethod.POST).getMasterSiteTs());
        assertEquals(2,count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(2,count("tuple_replication_timestamps WHERE site_url='https://replica.example'"));
        assertEquals(0,count("tuple_replication_timestamps WHERE site_url='https://origin.example'"));
    }

    @Test
    void decimalAndBinarySurviveWireRoundTripWithoutStorageLookup() throws Exception {
        final var event = event(1, "a", "1234567890123456789012.1234567890123456");
        event.getTuple().getData().put("data_blob", new byte[]{0, 1, -1, 0, 23});
        final var wire = json.readValue(json.writeValueAsString(event), DataReplicationDto.class);
        apply(wire, HttpMethod.POST);
        try (var connection = connection(); var row = connection.createStatement().executeQuery("SELECT * FROM samples")) {
            assertTrue(row.next());
            assertEquals(event.getTuple().getData().get("sample_value"), row.getBigDecimal("sample_value"));
            assertArrayEquals((byte[]) event.getTuple().getData().get("data_blob"), row.getBytes("data_blob"));
        }
    }

    @Test
    void booleanPayloadsPreserveNumericAndJdbcByteRepresentations() throws Exception {
        addBooleanColumn();
        final var values = java.util.Arrays.asList(true, false, "true", "false", 1, 0, "1", "0",
                new byte[]{'1'}, new byte[]{'0'}, 2, null);
        final Integer[] expected = {1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 2, null};
        for (int index = 0; index < values.size(); index++) {
            final var event = event(index + 1, "a", "1");
            event.getTuple().getData().put("injured", values.get(index));
            apply(event, index == 0 ? HttpMethod.POST : HttpMethod.PUT);
            try (var c = connection(); var row = c.createStatement().executeQuery("SELECT injured+0 FROM samples")) {
                assertTrue(row.next());
                assertEquals(expected[index], row.getObject(1), "Boolean representation at index " + index);
            }
        }
    }

    @Test
    void typedHistoryImportReconcilesTinyintBooleansWithoutLosingTrueValues() throws Exception {
        addBooleanColumn();
        try (var c = connection(); var s = c.createStatement()) {
            s.execute("CREATE TABLE source_samples LIKE samples");
            s.execute("INSERT INTO source_samples VALUES ('a',1,NULL,1),('b',2,NULL,0),('c',3,NULL,NULL)");
        }
        final var source = Database.builder().id(sourceDatabase).internalName(database.getInternalName())
                .creationLocation("https://origin.example").container(database.getContainer()).build();
        final var sourceRelation = Table.builder().id(sourceTable).internalName("source_samples").build();
        final var journal = new at.ac.tuwien.ifs.dbrepo.service.outbox.TupleReplicationOutboxServiceMariaDbImpl(json);
        final var exporter = new HistorySnapshotService(journal, "https://origin.example");
        final var importer = new HistorySnapshotService(journal, "https://replica.example");
        database.setReplicaUrls(Map.of("https://origin.example", sourceDatabase));
        table.setReplicaUrls(Map.of("https://origin.example", sourceTable));
        final UUID id = UUID.randomUUID();
        final var envelope = exporter.create(source, sourceRelation, new HistorySnapshotDto.Create(id, sourceTable, null));
        final var chunk = exporter.readChunk(source, id, 0);
        final var trueRow = HistorySnapshotCodec.rows(chunk, envelope.manifest().columns()).stream()
                .filter(row -> row.replicationKey().equals("a")).findFirst().orElseThrow();
        final Object transported = HistorySnapshotCodec.data(envelope.manifest(), trueRow).get("injured");
        assertEquals("1", transported instanceof byte[] bytes
                ? new String(bytes, java.nio.charset.StandardCharsets.US_ASCII) : transported);
        // Simulated peers share one SQL schema, so move the immutable transport artifact between them.
        try (var c = connection()) {
            for (String name : List.of("replication_history_current_keys", "replication_history_chunks", "replication_history_snapshots")) {
                try (var s = c.prepareStatement("DELETE FROM " + name + " WHERE snapshot_id=?")) {
                    s.setString(1, id.toString()); s.executeUpdate();
                }
            }
        }
        importer.beginImport(database, table, new HistorySnapshotDto.Import(table.getId(), envelope));
        importer.putChunk(database, id, chunk);
        importer.verifyImport(database, table, id);
        assertTrue(receiver.reconcile(database, table, id, importer).currentReconciled());
        assertTrue(receiver.reconcile(database, table, id, importer).currentReconciled());
        assertEquals(1, count("samples WHERE injured=1"));
        assertEquals(1, count("samples WHERE injured=0"));
        assertEquals(1, count("samples WHERE injured IS NULL"));
        assertEquals(3, count("samples FOR SYSTEM_TIME ALL"));
    }

    @Test
    void silentlyCoercedValuesRollBackInsteadOfPublishingAReceipt() throws Exception {
        try (var c = connection(); var s = c.createStatement()) {
            s.execute("CREATE TRIGGER coerce_value BEFORE INSERT ON samples FOR EACH ROW SET NEW.sample_value=0");
        }
        assertThrows(SQLException.class, () -> apply(event(1, "a", "1"), HttpMethod.POST));
        assertEquals(0, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(0, count("tuple_replication_inbox"));
        assertEquals(0, count("tuple_replication_heads WHERE event_sequence<>0"));
        assertEquals(0, count("tuple_replication_timestamps"));
    }

    @Test
    void floatingMutationsPreserveHistoryAndRejectLossyWrites() throws Exception {
        addFloatingColumn();
        final var first = event(1, "a", "1");
        first.getTuple().getData().put("floating_value", "-0.200");
        final var receipt = apply(first, HttpMethod.POST);
        final var second = event(2, "a", "2");
        second.getTuple().getData().put("floating_value", -0.3);
        apply(second, HttpMethod.PUT);
        assertEquals(json.valueToTree(receipt), json.valueToTree(apply(first, HttpMethod.POST)));
        assertEquals(2, count("samples FOR SYSTEM_TIME ALL"));
        final var lossy = event(3, "a", "3");
        lossy.getTuple().getData().put("floating_value", "-0.3001");
        assertThrows(SQLException.class, () -> apply(lossy, HttpMethod.PUT));
        assertEquals(2, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(2, count("tuple_replication_inbox"));
        try (var c = connection(); var row = c.createStatement().executeQuery("SELECT floating_value FROM samples")) {
            assertTrue(row.next());
            assertEquals("-0.300", row.getString(1));
        }
    }

    @Test
    void typedFloatingHistoryReconcilesWithoutChangingSourcePeriodsOrDuplicatingTargetHistory() throws Exception {
        addFloatingColumn();
        try (var c = connection(); var s = c.createStatement()) {
            s.execute("CREATE TABLE source_samples LIKE samples");
            s.execute("SET timestamp=1700000000.123456");
            s.execute("INSERT INTO source_samples VALUES ('a',1,NULL,-0.200),('b',2,NULL,-0.300),('c',3,NULL,NULL)");
            s.execute("SET timestamp=1700000010.654321");
            s.execute("UPDATE source_samples SET floating_value=-0.300 WHERE replication_key='a'");
        }
        final var source = Database.builder().id(sourceDatabase).internalName(database.getInternalName())
                .creationLocation("https://origin.example").container(database.getContainer()).build();
        final var sourceRelation = Table.builder().id(sourceTable).internalName("source_samples").build();
        final var journal = new at.ac.tuwien.ifs.dbrepo.service.outbox.TupleReplicationOutboxServiceMariaDbImpl(json);
        final var exporter = new HistorySnapshotService(journal, "https://origin.example");
        final var importer = new HistorySnapshotService(journal, "https://replica.example");
        database.setReplicaUrls(Map.of("https://origin.example", sourceDatabase));
        table.setReplicaUrls(Map.of("https://origin.example", sourceTable));
        final UUID id = UUID.randomUUID();
        final var envelope = exporter.create(source, sourceRelation, new HistorySnapshotDto.Create(id, sourceTable, null));
        final var chunk = exporter.readChunk(source, id, 0);
        assertEquals(4, envelope.manifest().rows());
        try (var c = connection()) {
            for (String name : List.of("replication_history_current_keys", "replication_history_chunks", "replication_history_snapshots")) {
                try (var s = c.prepareStatement("DELETE FROM " + name + " WHERE snapshot_id=?")) {
                    s.setString(1, id.toString()); s.executeUpdate();
                }
            }
        }
        importer.beginImport(database, table, new HistorySnapshotDto.Import(table.getId(), envelope));
        importer.putChunk(database, id, chunk);
        assertTrue(receiver.reconcile(database, table, id, importer).currentReconciled());
        assertTrue(receiver.reconcile(database, table, id, importer).currentReconciled());
        assertEquals(3, count("samples FOR SYSTEM_TIME ALL"));
        assertEquals(4, count(at.ac.tuwien.ifs.dbrepo.service.impl.TupleVersionHistory.importedName(table)));
        try (var c = connection(); var row = c.createStatement().executeQuery(
                "SELECT COUNT(*) FROM source_samples FOR SYSTEM_TIME ALL s JOIN "
                        + at.ac.tuwien.ifs.dbrepo.service.impl.TupleVersionHistory.importedName(table)
                        + " h ON h.replication_key=s.replication_key AND h._master_site_ts=s.ROW_START"
                        + " WHERE BINARY h.floating_value <=> BINARY s.floating_value")) {
            assertTrue(row.next());
            assertEquals(4, row.getInt(1));
        }
    }

    private void addFloatingColumn() throws SQLException {
        final var columns = new java.util.ArrayList<>(table.getColumns());
        columns.add(Column.builder().internalName("floating_value").columnType(ColumnType.DOUBLE).build());
        table.setColumns(columns);
        try (var c = connection(); var s = c.createStatement()) {
            s.execute("SET STATEMENT system_versioning_alter_history=KEEP FOR ALTER TABLE samples ADD floating_value DOUBLE(12,3)");
        }
    }

    private void addBooleanColumn() throws SQLException {
        final var columns = new java.util.ArrayList<>(table.getColumns());
        columns.add(Column.builder().internalName("injured").columnType(ColumnType.BOOL).build());
        table.setColumns(columns);
        try (var c = connection(); var s = c.createStatement()) {
            s.execute("SET STATEMENT system_versioning_alter_history=KEEP FOR ALTER TABLE samples ADD injured TINYINT(1)");
        }
    }

    @Test
    void mismatchedTargetAndChangedOriginGenerationAreRejected() throws Exception {
        final var first = event(1, "a", "1");
        first.getTable().setReplicaUrls(Map.of("https://replica.example", UUID.randomUUID()));
        assertThrows(TableMalformedException.class, () -> apply(first, HttpMethod.POST));
        apply(event(1, "a", "1"), HttpMethod.POST);
        final var differentOrigin = event(2, "a", "2");
        differentOrigin.getTable().setId(UUID.randomUUID());
        assertThrows(TableMalformedException.class, () -> apply(differentOrigin, HttpMethod.PUT));
        assertEquals(1, count("samples FOR SYSTEM_TIME ALL"));
    }

    @Test
    void legacyAndWrongOriginWritesFailClosed() throws Exception {
        final var event = event(1, "a", "1");
        event.setEventId(null);
        assertThrows(TableMalformedException.class, () -> apply(event, HttpMethod.POST));
        event.setEventId(UUID.randomUUID());
        event.getDatabase().setCreationLocation("https://unrelated.example");
        assertThrows(TableMalformedException.class, () -> apply(event, HttpMethod.POST));
        event.getDatabase().setCreationLocation("https://origin.example");
        database.setCreationLocation("https://replica.example");
        table.setCreationLocation("https://replica.example");
        assertThrows(TableMalformedException.class, () -> apply(event, HttpMethod.POST));
        assertEquals(0, count("samples"));
    }

    private DataReplicationDto event(long sequence, String key, String value) {
        final Map<String, Object> data = new LinkedHashMap<>();
        data.put("replication_key", key);
        data.put("sample_value", new BigDecimal(value));
        data.put("data_blob", null);
        return DataReplicationDto.builder().eventId(UUID.randomUUID()).eventSequence(sequence)
                .database(DatabaseDto.builder().id(sourceDatabase).creationLocation("https://origin.example")
                        .replicaUrls(Map.of("https://replica.example", database.getId())).build())
                .table(TableDto.builder().id(sourceTable).creationLocation("https://origin.example")
                        .replicaUrls(Map.of("https://replica.example", table.getId())).build())
                .tuple(TupleWithTimestampsDto.builder().replicationKey(key).data(data)
                        .insertedAt(Instant.parse("2026-09-01T10:00:00.123456Z").plusSeconds(sequence)).build()).build();
    }

    private TupleWithTimestampsDto apply(DataReplicationDto event, HttpMethod method) throws Exception {
        return receiver.apply(database, table, event, method);
    }

    private Connection connection() throws SQLException {
        return DriverManager.getConnection(url + "/replication_inbox_test" + "?sslMode=disable", "root", password);
    }

    private long count(String relation) throws SQLException {
        try (var connection = connection(); var result = connection.createStatement().executeQuery("SELECT COUNT(*) FROM " + relation)) {
            assertTrue(result.next());
            return result.getLong(1);
        }
    }
}
