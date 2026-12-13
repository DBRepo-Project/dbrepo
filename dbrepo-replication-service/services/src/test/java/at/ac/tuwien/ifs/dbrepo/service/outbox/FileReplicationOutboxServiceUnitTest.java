package at.ac.tuwien.ifs.dbrepo.service.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class FileReplicationOutboxServiceUnitTest {

    private final java.util.List<FileReplicationOutboxService> opened = new java.util.ArrayList<>();

    @AfterEach
    void closeStores() throws Exception {
        for (var service : opened) service.close();
    }

    @TempDir
    Path tempDir;

    @Test
    public void enqueueShouldPersistPendingEntry() {
        final FileReplicationOutboxService service = service();
        final UUID databaseId = UUID.randomUUID();

        final ReplicationOutboxEntry entry = service.enqueue(ReplicationOutboxOperationType.DATABASE_CREATE,
                "http://site-a", HttpMethod.POST, Map.of("id", databaseId.toString()), databaseId, null, null, null,
                "connection refused");

        assertNotNull(entry.getId());
        assertEquals(ReplicationOutboxStatus.PENDING, entry.getStatus());
        assertEquals(1, service.findAll().size());
        assertEquals(1, service.findDue(Instant.now(), 10).size());
    }

    @Test
    void conflictingBootstrapBatchCannotPersistAnIncompletePrefix() {
        final var service = service();
        final var original = enqueue(service);
        final var newJob = ReplicationOutboxEntry.builder().id(UUID.randomUUID())
                .operationType(ReplicationOutboxOperationType.DATABASE_CREATE).targetSiteUrl("http://site-a").build();
        final var conflict = ReplicationOutboxEntry.builder().id(original.getId())
                .operationType(ReplicationOutboxOperationType.DATABASE_PREPARE).targetSiteUrl("http://other-site").build();
        assertThrows(IllegalArgumentException.class, () -> service.enqueueAll(java.util.List.of(newJob, conflict)));
        assertEquals(1, service.findAll().size());
        assertTrue(service.findById(newJob.getId()).isEmpty());
    }

    @Test
    public void markSucceededShouldRemoveEntryFromDueRetries() {
        final FileReplicationOutboxService service = service();
        final ReplicationOutboxEntry entry = service.enqueue(ReplicationOutboxOperationType.VIEW_CREATE,
                "http://site-a", HttpMethod.POST, Map.of("name", "view"), UUID.randomUUID(), null,
                UUID.randomUUID(), null, "timeout");

        service.markSucceeded(entry.getId());

        assertEquals(ReplicationOutboxStatus.SUCCEEDED, service.findById(entry.getId()).orElseThrow().getStatus());
        assertTrue(service.findDue(Instant.now(), 10).isEmpty());
    }

    @Test
    void snapshotCheckpointIsBoundOnceAndSurvivesRestart() throws Exception {
        final var service = service();
        final var entry = service.enqueue(ReplicationOutboxOperationType.HISTORY_SYNC,
                "http://site-a", HttpMethod.POST, Map.of("checkpointCaptured", false),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "queued");
        final var captured = Map.of("checkpointCaptured", true, "boundary", 17);
        assertTrue(service.bindSnapshotCheckpoint(entry.getId(), entry.getPayloadJson(), captured));
        assertFalse(service.bindSnapshotCheckpoint(entry.getId(), entry.getPayloadJson(), Map.of("boundary", 99)));
        final String payload = service.findById(entry.getId()).orElseThrow().getPayloadJson();
        service.close();
        final var restarted = service();
        assertEquals(payload, restarted.findById(entry.getId()).orElseThrow().getPayloadJson());
        restarted.cancel(entry.getId(), "Test cancellation", "operator");
        assertFalse(restarted.bindSnapshotCheckpoint(entry.getId(), payload, captured));
        final var ordinary = enqueue(restarted);
        assertFalse(restarted.bindSnapshotCheckpoint(ordinary.getId(), ordinary.getPayloadJson(), captured));
        assertEquals(ordinary.getPayloadJson(), restarted.findById(ordinary.getId()).orElseThrow().getPayloadJson());
    }

    @Test
    public void dependencyWaitSurvivesRestartAndAdvancesBackoff() throws Exception {
        final FileReplicationOutboxService service = service();
        final ReplicationOutboxEntry entry = enqueue(service);
        service.defer(entry.getId(), "Waiting for replica table mapping", Duration.ofMinutes(1));
        service.close();
        final ReplicationOutboxEntry restored = service().findById(entry.getId()).orElseThrow();
        assertEquals(ReplicationOutboxStatus.PENDING, restored.getStatus());
        assertEquals(1, restored.getAttempts());
        assertTrue(restored.getNextAttemptAt().isAfter(Instant.now()));
        assertEquals("Waiting for replica table mapping", restored.getLastError());
    }

    @Test
    public void markFailedShouldScheduleRetryUntilMaxAttempts() {
        final FileReplicationOutboxService service = service();
        final ReplicationOutboxEntry entry = service.enqueue(ReplicationOutboxOperationType.DATA_CREATE,
                "http://site-a", HttpMethod.POST, Map.of("key", "tuple-1"), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), "timeout");

        service.markFailed(entry.getId(), "still down", Duration.ofMinutes(5), 2);

        final ReplicationOutboxEntry pending = service.findById(entry.getId()).orElseThrow();
        assertEquals(ReplicationOutboxStatus.PENDING, pending.getStatus());
        assertEquals(1, pending.getAttempts());
        assertFalse(service.findDue(Instant.now(), 10).contains(pending));

        service.markFailed(entry.getId(), "still down", Duration.ofMinutes(5), 2);

        final ReplicationOutboxEntry failed = service.findById(entry.getId()).orElseThrow();
        assertEquals(ReplicationOutboxStatus.FAILED, failed.getStatus());
        assertEquals(2, failed.getAttempts());
    }

    @Test
    void purgeFenceQuarantinesAtPrepareThenScrubsAtCommitAcrossRestarts() throws Exception {
        var before = service();
        var database = UUID.randomUUID();
        var table = UUID.randomUUID();
        var other = UUID.randomUUID();
        var operation = UUID.randomUUID();
        var subsets = java.util.Set.of(UUID.randomUUID());
        var subject = before.enqueue(ReplicationOutboxOperationType.DATA_UPDATE, "https://peer", HttpMethod.PUT,
                Map.of("database", Map.of("id", database), "table", Map.of("id", table), "tuple", "sensitive-row"),
                database, table, null, null, "sensitive-response");
        before.markSucceeded(subject.getId());
        var pending = before.enqueue(ReplicationOutboxOperationType.TABLE_CREATE, "https://peer", HttpMethod.POST,
                Map.of("databaseId", database, "creationId", table), database, table, null, null, null);
        var unrelated = before.enqueue(ReplicationOutboxOperationType.DATA_CREATE, "https://peer", HttpMethod.POST,
                Map.of("database", Map.of("id", database, "tables", java.util.List.of("old-catalog")), "table", Map.of("id", other), "tuple", "another-row"),
                database, other, null, null, null);
        assertThrows(IllegalStateException.class, () -> before.commitPurge(database, table, operation));
        before.preparePurge(database, table, operation, java.util.Set.of(), "archived");
        before.preparePurge(database, table, operation, subsets, "archived");
        assertThrows(IllegalStateException.class, () ->
                before.preparePurge(database, table, operation, java.util.Set.of(), "archived"));
        assertTrue(before.findById(subject.getId()).orElseThrow().getPayloadJson().contains("sensitive-row"));
        assertTrue(before.findDue(Instant.now(), 10).stream().noneMatch(e -> e.getId().equals(pending.getId())));
        before.close();

        var prepared = service();
        assertTrue(prepared.hasPreparedPurge(database));
        assertEquals(subsets, prepared.purgeFences().getFirst().affectedSubsets());
        assertEquals(operation, prepared.findById(pending.getId()).orElseThrow().getPurgeOperationId());
        prepared.markFailed(pending.getId(), "stale", Duration.ZERO, 1);
        assertThrows(IllegalStateException.class, () -> prepared.preparePurge(database, table, UUID.randomUUID(), subsets, "archived"));
        assertThrows(IllegalStateException.class, () -> prepared.enqueue(ReplicationOutboxOperationType.HISTORY_SYNC,
                "https://peer", HttpMethod.POST, Map.of("snapshotId", UUID.randomUUID(), "pageSize", 2),
                database, table, null, null, null));
        prepared.commitPurge(database, table, operation);
        prepared.close();

        var completed = service();
        completed.commitPurge(database, table, operation);
        completed.preparePurge(database, table, operation, subsets, "archived");
        assertThrows(IllegalStateException.class, () -> completed.preparePurge(database, table, operation,
                java.util.Set.of(subsets.iterator().next(), UUID.randomUUID()), "archived"));
        assertTrue(completed.isPurgeCommitted(database, table));
        assertFalse(completed.hasPreparedPurge(database));
        assertEquals(ReplicationOutboxStatus.CANCELLED, completed.findById(subject.getId()).orElseThrow().getStatus());
        var saved = Files.readString(tempDir.resolve("outbox.json"));
        assertFalse(saved.contains("sensitive"));
        assertFalse(saved.contains("old-catalog"));
        assertTrue(completed.findById(unrelated.getId()).orElseThrow().getPayloadJson().contains("another-row"));
        assertEquals(java.util.List.of(unrelated.getId()), completed.findDue(Instant.now(), 10).stream().map(ReplicationOutboxEntry::getId).toList());
    }

    @Test
    void unprovableOwnershipOrBootstrapDependencyBlocksPreparationWithoutDiscardingJobs() {
        var store = service();
        var database = UUID.randomUUID();
        var table = UUID.randomUUID();
        var entry = store.enqueue(ReplicationOutboxOperationType.TABLE_CREATE, "https://peer", HttpMethod.POST,
                Map.of("creationId", table, "databaseId", database), database, table, null, null, null);
        var dependent = ReplicationOutboxEntry.builder().id(UUID.randomUUID()).operationType(ReplicationOutboxOperationType.SUBSET_BACKFILL)
                .status(ReplicationOutboxStatus.PENDING).localDatabaseId(database).targetSiteUrl("https://peer")
                .dependencies(java.util.List.of(entry.getId())).build();
        store.enqueueAll(java.util.List.of(dependent));
        var ambiguous = store.enqueue(ReplicationOutboxOperationType.DATA_CREATE, "https://peer", HttpMethod.POST,
                Map.of("database", Map.of("id", database), "table", Map.of("id", table)), database, UUID.randomUUID(), null, null, null);
        assertTrue(store.purgeBlockers(database, table, "archived").contains("unresolved_outbox_scope:" + ambiguous.getId()));
        assertTrue(store.purgeBlockers(database, table, "archived").contains("active_dependency_on_fenced_outbox_job:" + dependent.getId()));
        assertThrows(IllegalStateException.class, () -> store.preparePurge(database, table, UUID.randomUUID(), java.util.Set.of(), "archived"));
        assertTrue(store.purgeFences().isEmpty());
    }

    @Test
    void queuedForeignKeyNamesAreCheckedBeforeAndAfterPreparation() {
        var store = service();
        var database = UUID.randomUUID();
        var table = UUID.randomUUID();
        var other = UUID.randomUUID();
        var payload = Map.of("databaseId", database, "creationId", other, "createTableDto",
                Map.of("constraints", Map.of("foreign_keys", java.util.List.of(Map.of("referenced_table", "sensors")))));
        store.enqueue(ReplicationOutboxOperationType.TABLE_CREATE, "https://peer", HttpMethod.POST, payload,
                database, other, null, null, null);
        assertFalse(store.purgeBlockers(database, table, "SENSORS").isEmpty());
        assertFalse(store.purgeBlockers(database, table, null).isEmpty());
        assertTrue(store.purgeBlockers(database, table, "archived").isEmpty());
        store.preparePurge(database, table, UUID.randomUUID(), java.util.Set.of(), "archived");
        var late = Map.of("databaseId", database, "creationId", other, "createTableDto",
                Map.of("constraints", Map.of("foreign_keys", java.util.List.of(Map.of("referenced_table", "ARCHIVED")))));
        assertThrows(IllegalStateException.class, () -> store.enqueue(ReplicationOutboxOperationType.TABLE_CREATE,
                "https://peer", HttpMethod.POST, late, database, other, null, null, null));
    }

    private FileReplicationOutboxService service() {
        final var service = new FileReplicationOutboxService(new ObjectMapper().findAndRegisterModules(),
                tempDir.resolve("outbox.json").toString());
        opened.add(service);
        return service;
    }

    @Test
    void exhaustedTransportFailureRemainsFailedButRecoversAfterRestart() throws Exception {
        final var service = service();
        final var entry = enqueue(service);
        for (int i = 0; i < 25; i++) {
            service.markFailed(entry.getId(), "offline", Duration.ofMinutes(15), 20, true);
        }
        service.close();
        final var restarted = service();
        final var failed = restarted.findById(entry.getId()).orElseThrow();
        assertEquals(ReplicationOutboxStatus.FAILED, failed.getStatus());
        assertEquals(25, failed.getAttempts());
        assertTrue(restarted.findDue(Instant.now(), 25).isEmpty());
        assertEquals(entry.getId(), restarted.findDue(failed.getNextAttemptAt(), 25).getFirst().getId());
        restarted.markSucceeded(entry.getId());
        restarted.markFailed(entry.getId(), "late error", Duration.ofMinutes(15), 20, true);
        assertEquals(ReplicationOutboxStatus.SUCCEEDED, restarted.findById(entry.getId()).orElseThrow().getStatus());
        assertEquals(entry.getPayloadJson(), restarted.findById(entry.getId()).orElseThrow().getPayloadJson());
    }

    @Test
    void dependencyWaitingKeepsFailedAlertAndPermanentFailureStopsAutomaticRetries() {
        final var service = service();
        final var entry = enqueue(service);
        service.markFailed(entry.getId(), "offline", Duration.ofMinutes(15), 1, true);
        service.defer(entry.getId(), "waiting for table mapping", Duration.ofMinutes(15), 20);
        final var waiting = service.findById(entry.getId()).orElseThrow();
        assertEquals(ReplicationOutboxStatus.FAILED, waiting.getStatus());
        assertEquals(2, waiting.getAttempts());
        assertNotNull(waiting.getNextAttemptAt());
        service.markFailed(entry.getId(), "404 not found", Duration.ofMinutes(15), 20, false);
        assertTrue(service.findDue(Instant.now().plus(Duration.ofDays(100)), 25).isEmpty());
        assertEquals(1, service.findAll().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"broken-json", "null", "{}", "[null]", ""})
    public void corruptOutboxMustNotBeReportedEmptyOrOverwritten(String content) throws Exception {
        final Path path = tempDir.resolve("outbox.json");
        Files.writeString(path, content);
        final FileReplicationOutboxService service = service();

        assertThrows(UncheckedIOException.class, service::findAll);
        assertThrows(UncheckedIOException.class, () -> enqueue(service));

        assertEquals(content, Files.readString(path));
    }

    @Test
    public void unreadableOutboxMustNotBeReportedEmpty() throws Exception {
        Files.createDirectory(tempDir.resolve("outbox.json"));
        assertThrows(UncheckedIOException.class, () -> service().findAll());
    }

    @Test
    public void failedEnqueueMustPreserveExistingBacklogAndPropagate() throws Exception {
        final FileReplicationOutboxService service = service();
        final ReplicationOutboxEntry original = enqueue(service);
        final String persisted = Files.readString(tempDir.resolve("outbox.json"));
        Files.createDirectory(tempDir.resolve("outbox.json.tmp"));

        assertThrows(UncheckedIOException.class, () -> enqueue(service));

        assertEquals(persisted, Files.readString(tempDir.resolve("outbox.json")));
        service.close();
        assertEquals(original.getId(), service().findAll().getFirst().getId());
    }

    @Test
    public void failedStatusWriteMustRemainPendingAfterRestart() throws Exception {
        final FileReplicationOutboxService service = service();
        final ReplicationOutboxEntry entry = enqueue(service);
        Files.createDirectory(tempDir.resolve("outbox.json.tmp"));

        assertThrows(UncheckedIOException.class, () -> service.markSucceeded(entry.getId()));
        service.close();
        final var restarted = service();
        assertEquals(ReplicationOutboxStatus.PENDING, restarted.findById(entry.getId()).orElseThrow().getStatus());
        Files.delete(tempDir.resolve("outbox.json.tmp"));
        restarted.markSucceeded(entry.getId());
        restarted.close();
        assertEquals(ReplicationOutboxStatus.SUCCEEDED, service().findById(entry.getId()).orElseThrow().getStatus());
    }

    @Test
    void secondWriterCannotOpenStoreUntilFirstStops() throws Exception {
        final var first = service();
        final var entry = enqueue(first);
        final var second = service();
        assertThrows(java.nio.channels.OverlappingFileLockException.class, second::initialize);
        first.close();
        second.initialize();
        assertEquals(entry.getId(), second.findAll().getFirst().getId());
        assertThrows(IllegalStateException.class, first::findAll);
    }

    @Test
    void deletedOutboxIsNotSilentlyRecreated() throws Exception {
        final var service = service();
        enqueue(service);
        Files.delete(tempDir.resolve("outbox.json"));
        assertThrows(UncheckedIOException.class, service::findAll);
        assertThrows(UncheckedIOException.class, () -> enqueue(service));
        assertFalse(Files.exists(tempDir.resolve("outbox.json")));
    }

    @Test
    void operatingSystemLockExcludesAnotherJvmAndSurvivesRestart() throws Exception {
        final var first = service();
        enqueue(first);
        assertEquals(12, probeWriter());
        first.close();
        assertEquals(0, probeWriter());
    }

    private int probeWriter() throws Exception {
        final Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                WriterProbe.class.getName(), tempDir.resolve("outbox.json").toString())
                .redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS));
            return process.exitValue();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    public static class WriterProbe {
        public static void main(String[] args) throws Exception {
            try (var service = new FileReplicationOutboxService(new ObjectMapper(), args[0])) {
                service.initialize();
                if (service.findAll().size() != 1) System.exit(13);
            } catch (IllegalStateException e) {
                System.exit(12);
            }
        }
    }

    private ReplicationOutboxEntry enqueue(FileReplicationOutboxService service) {
        return service.enqueue(ReplicationOutboxOperationType.DATABASE_CREATE, "https://peer.example",
                HttpMethod.POST, Map.of("name", "test"), UUID.randomUUID(), null, null, null, "timeout");
    }

    @Test
    void operatorCancellationIsDurableIdempotentAndCannotBeOverwrittenByLateResults() throws Exception {
        final var service = service();
        final var entry = enqueue(service);
        service.markFailed(entry.getId(), "offline", Duration.ofMinutes(15), 1, true);
        final var cancelled = service.cancel(entry.getId(), "Replica was retired", "operator");
        service.cancel(entry.getId(), "Different reason", "another-operator");
        service.markSucceeded(entry.getId());
        service.markFailed(entry.getId(), "late failure", Duration.ofMinutes(15), 20, true);
        service.defer(entry.getId(), "late dependency wait", Duration.ofMinutes(15));
        service.close();
        final var restarted = service();
        final var restored = restarted.findById(entry.getId()).orElseThrow();
        assertEquals(ReplicationOutboxStatus.CANCELLED, restored.getStatus());
        assertEquals(cancelled.getCancelledAt(), restored.getCancelledAt());
        assertEquals("operator", restored.getCancelledBy());
        assertEquals("Replica was retired", restored.getCancellationReason());
        assertEquals("offline", restored.getLastError());
        assertEquals(1, restored.getAttempts());
        assertEquals(entry.getPayloadJson(), restored.getPayloadJson());
        assertTrue(restarted.findDue(Instant.now().plus(Duration.ofDays(100)), 25).isEmpty());
        assertEquals(1, restarted.findAll().size());
    }

    @Test
    void cancellationRejectsUnknownSuccessfulAndUnauditableRequests() {
        final var service = service();
        final var entry = enqueue(service);
        assertThrows(IllegalArgumentException.class, () -> service.cancel(entry.getId(), " ", "operator"));
        assertThrows(IllegalArgumentException.class, () -> service.cancel(entry.getId(), "x".repeat(2001), "operator"));
        assertThrows(IllegalArgumentException.class, () -> service.cancel(entry.getId(), "Retired", " "));
        assertThrows(java.util.NoSuchElementException.class,
                () -> service.cancel(UUID.randomUUID(), "Retired", "operator"));
        service.markSucceeded(entry.getId());
        assertThrows(IllegalStateException.class, () -> service.cancel(entry.getId(), "Retired", "operator"));
    }

    @Test
    void failedCancellationWriteDoesNotSuppressPendingWork() throws Exception {
        final var service = service();
        final var entry = enqueue(service);
        Files.createDirectory(tempDir.resolve("outbox.json.tmp"));
        assertThrows(UncheckedIOException.class, () -> service.cancel(entry.getId(), "Retired", "operator"));
        service.close();
        assertEquals(ReplicationOutboxStatus.PENDING, service().findById(entry.getId()).orElseThrow().getStatus());
    }
}
