package at.ac.tuwien.ifs.dbrepo.service.outbox;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.Set;
import java.util.HashSet;

@Service
public class FileReplicationOutboxService implements ReplicationOutboxService, AutoCloseable {

    private static final TypeReference<List<ReplicationOutboxEntry>> ENTRY_LIST =
            new TypeReference<>() {
            };

    private final ObjectMapper objectMapper;
    private final Path outboxPath;
    private FileChannel lockChannel;
    private FileLock writerLock;
    private boolean closed;
    private boolean persisted;
    private List<ReplicationPurgeFence> fences = new ArrayList<>();
    // The writer holds the filesystem lock until close. Null means a reload is required
    // (initial startup or a write whose durable outcome is uncertain).
    private List<ReplicationPurgeFence> fenceSnapshot;

    private record State(int version, List<ReplicationOutboxEntry> entries, List<ReplicationPurgeFence> fences) { }

    private enum Scope { SUBJECT, UNRELATED, UNKNOWN }

    private Scope scope(ReplicationOutboxEntry entry, UUID database, UUID table, String internalName) {
        if (entry.getOperationType() == null || entry.getId() == null || entry.getStatus() == null
                || entry.getLocalDatabaseId() == null) return Scope.UNKNOWN;
        if (entry.getPurgeOperationId() == null && !validPayloadIdentity(entry)) return Scope.UNKNOWN;
        boolean localDatabase = database.equals(entry.getLocalDatabaseId());
        boolean remoteDatabase = database.equals(entry.getRemoteDatabaseId());
        if (localDatabase && table.equals(entry.getLocalTableId()) || remoteDatabase && table.equals(entry.getRemoteTableId()))
            return Scope.SUBJECT;
        if (table.equals(entry.getLocalTableId()) || table.equals(entry.getRemoteTableId()))
            return Scope.UNKNOWN;
        if (entry.getOperationType() == ReplicationOutboxOperationType.TABLE_REPLICA_SYNC) {
            if ((entry.getSourceDatabaseId() == null) != (entry.getSourceTableId() == null)) return Scope.UNKNOWN;
            if (entry.getSourceDatabaseId() != null && entry.getSourceTableId() != null)
                return database.equals(entry.getSourceDatabaseId()) && table.equals(entry.getSourceTableId()) ? Scope.SUBJECT : Scope.UNRELATED;
            // Legacy foreign-to-foreign mappings did not retain the originating table.
            if (!localDatabase && !remoteDatabase) return Scope.UNKNOWN;
        }
        if (entry.getOperationType() == ReplicationOutboxOperationType.TIMESTAMP_SYNC && entry.getPayloadJson() != null) {
            try {
                for (var timestamp : objectMapper.readTree(entry.getPayloadJson())) {
                    if (matches(timestamp.path("databaseId"), database) && matches(timestamp.path("tableId"), table))
                        return Scope.UNKNOWN; // A batch references the subject under another job's routing identity.
                }
            } catch (IOException malformed) {
                return Scope.UNKNOWN;
            }
        }
        if (!localDatabase && !remoteDatabase) return Scope.UNRELATED;
        if (entry.getOperationType() == ReplicationOutboxOperationType.TABLE_CREATE && entry.getPayloadJson() != null) {
            try {
                var keys = objectMapper.readTree(entry.getPayloadJson()).path("createTableDto").path("constraints").path("foreign_keys");
                if (!keys.isMissingNode() && !keys.isNull() && !keys.isArray()) return Scope.UNKNOWN;
                for (var key : keys) {
                    var name = key.path("referenced_table").textValue();
                    if (ReplicationPurgeFence.coversForeignKey(internalName, name)) return Scope.UNKNOWN;
                }
            } catch (IOException malformed) {
                return Scope.UNKNOWN;
            }
        }
        return switch (entry.getOperationType()) {
            case DATABASE_PREPARE, DATABASE_CREATE, DATABASE_REPLICA_SYNC, TOMBSTONE_INSTALL, SUBSET_BACKFILL -> Scope.UNRELATED;
            case VIEW_CREATE -> Scope.UNKNOWN;
            case TABLE_CREATE, TABLE_DELETE, TABLE_REPLICA_SYNC, HISTORY_SYNC, DATA_CREATE, DATA_UPDATE,
                    DATA_DELETE, TIMESTAMP_SYNC -> entry.getLocalTableId() == null || remoteDatabase && entry.getRemoteTableId() == null
                    ? Scope.UNKNOWN : Scope.UNRELATED;
        };
    }

    /** Cross-check identities inside retained, deliverable records against the routing columns.
     * Timestamp batches also carry identities for sites other than the delivery destination. */
    private boolean validPayloadIdentity(ReplicationOutboxEntry entry) {
        try {
            var json = entry.getPayloadJson() == null ? null : objectMapper.readTree(entry.getPayloadJson());
            return switch (entry.getOperationType()) {
                case DATA_CREATE, DATA_UPDATE, DATA_DELETE -> json != null
                        && matches(json.path("database").path("id"), entry.getLocalDatabaseId())
                        && matches(json.path("table").path("id"), entry.getLocalTableId());
                case TABLE_CREATE -> json != null && matches(json.path("databaseId"), entry.getLocalDatabaseId())
                        && matches(json.path("creationId"), entry.getLocalTableId());
                case TABLE_DELETE -> json != null && matches(json.path("databaseId"), entry.getLocalDatabaseId())
                        && matches(json.path("tableId"), entry.getLocalTableId());
                case TABLE_REPLICA_SYNC -> json != null && matches(json.path("replica_table_id"), entry.getRemoteTableId());
                case TIMESTAMP_SYNC -> {
                    if (json == null || !json.isArray() || json.isEmpty()) yield false;
                    boolean local = false;
                    for (var timestamp : json) {
                        UUID db = UUID.fromString(timestamp.required("databaseId").textValue());
                        UUID table = UUID.fromString(timestamp.required("tableId").textValue());
                        if (db.equals(entry.getLocalDatabaseId())) {
                            if (!table.equals(entry.getLocalTableId())) yield false;
                            local = true;
                        }
                        if (db.equals(entry.getRemoteDatabaseId()) && !table.equals(entry.getRemoteTableId())) yield false;
                    }
                    yield local;
                }
                case HISTORY_SYNC -> json != null && json.hasNonNull("snapshotId") && json.path("pageSize").asInt() > 0;
                case DATABASE_CREATE -> json != null && matches(json.path("creationId"), entry.getLocalDatabaseId());
                case DATABASE_REPLICA_SYNC -> json != null && matches(json.path("replica_database_id"), entry.getRemoteDatabaseId());
                case DATABASE_PREPARE, SUBSET_BACKFILL -> json == null || json.isNull();
                case VIEW_CREATE -> json != null && matches(json.path("databaseId"), entry.getLocalDatabaseId());
                case TOMBSTONE_INSTALL -> json != null && matches(json.path("sourceDatabaseId"), entry.getLocalDatabaseId())
                        && json.hasNonNull("sourceTableId") && json.hasNonNull("operationId");
            };
        } catch (IOException | RuntimeException malformed) {
            return false;
        }
    }

    private static boolean matches(com.fasterxml.jackson.databind.JsonNode field, UUID expected) {
        return expected != null && expected.toString().equalsIgnoreCase(field.textValue());
    }

    private void requireEnqueueAllowed(ReplicationOutboxEntry entry) {
        for (var fence : fences) {
            // The sender checks the current catalog again on every view delivery, including retries.
            if (fence.committed() && entry.getOperationType() == ReplicationOutboxOperationType.VIEW_CREATE
                    && fence.databaseId().equals(entry.getLocalDatabaseId()) && validPayloadIdentity(entry)) continue;
            if (scope(entry, fence.databaseId(), fence.tableId(), fence.internalName()) != Scope.UNRELATED
                    || !fence.committed() && fence.databaseId().equals(entry.getLocalDatabaseId())
                    && entry.getLocalTableId() == null)
                throw new IllegalStateException("Replication delivery conflicts with a durable table purge fence");
        }
    }

    @Override
    public synchronized List<ReplicationPurgeFence> purgeFences() {
        if (closed) throw new IllegalStateException("Replication outbox is closed");
        if (fenceSnapshot == null) readEntries();
        return fenceSnapshot;
    }

    @Override
    public synchronized List<String> purgeBlockers(UUID database, UUID table, String internalName) {
        return blockers(readEntries(), database, table, internalName);
    }

    private List<String> blockers(List<ReplicationOutboxEntry> entries, UUID database, UUID table, String internalName) {
        final var blockers = new ArrayList<String>();
        final var subjects = new HashSet<UUID>();
        for (var entry : entries) {
            switch (scope(entry, database, table, internalName)) {
                case SUBJECT -> subjects.add(entry.getId());
                case UNKNOWN -> blockers.add("unresolved_outbox_scope:" + entry.getId());
                default -> { }
            }
        }
        for (var entry : entries) {
            if (!subjects.contains(entry.getId()) && entry.getStatus() != ReplicationOutboxStatus.CANCELLED
                    && entry.getStatus() != ReplicationOutboxStatus.SUCCEEDED && entry.getDependencies() != null
                    && entry.getDependencies().stream().anyMatch(subjects::contains))
                blockers.add("active_dependency_on_fenced_outbox_job:" + entry.getId());
        }
        return blockers;
    }

    @Override
    public synchronized void preparePurge(UUID database, UUID table, UUID operation, Set<UUID> affectedSubsets, String internalName) {
        var entries = readEntries();
        for (var fence : fences) {
            if (database.equals(fence.databaseId()) && table.equals(fence.tableId())) {
                if (!operation.equals(fence.operationId()) || !java.util.Objects.equals(fence.internalName(), internalName)
                        || !affectedSubsets.containsAll(fence.affectedSubsets())) {
                    throw new IllegalStateException("Conflicting replication purge operation");
                }
                if (fence.affectedSubsets().equals(affectedSubsets)) return;
                if (fence.committed()) throw new IllegalStateException("Cannot extend a committed purge");
                fences.set(fences.indexOf(fence), new ReplicationPurgeFence(database, table, operation, false,
                        affectedSubsets, internalName));
                writeEntries(entries);
                return;
            }
            if (operation.equals(fence.operationId())) throw new IllegalStateException("Replication purge identity reused");
        }
        var unresolved = blockers(entries, database, table, internalName);
        if (!unresolved.isEmpty()) throw new IllegalStateException(String.join(", ", unresolved));
        var fence = new ReplicationPurgeFence(database, table, operation, false, affectedSubsets, internalName);
        entries.stream().filter(e -> scope(e, database, table, internalName) == Scope.SUBJECT)
                .forEach(e -> e.setPurgeOperationId(operation));
        fences.add(fence);
        writeEntries(entries);
    }

    private void minimizeEventCatalog(ReplicationOutboxEntry entry) {
        try {
            var json = objectMapper.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .without(com.fasterxml.jackson.databind.cfg.JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
                    .readTree(entry.getPayloadJson());
            if (!json.required("database").hasNonNull("tables") && !json.required("database").hasNonNull("subsets")
                    && !json.required("database").hasNonNull("views")) return;
            ((com.fasterxml.jackson.databind.node.ObjectNode) json.required("database")).retain("id", "creation_location", "replica_urls");
            ((com.fasterxml.jackson.databind.node.ObjectNode) json.required("table")).retain("id", "database_id", "creation_location", "replica_urls");
            entry.setPayloadJson(objectMapper.writeValueAsString(json));
        } catch (IOException invalid) {
            throw new IllegalStateException("Cannot verify retained event catalog", invalid);
        }
    }

    @Override
    public synchronized void commitPurge(UUID database, UUID table, UUID operation) {
        var entries = readEntries();
        var fence = fences.stream().filter(f -> f.databaseId().equals(database) && f.tableId().equals(table)
                && f.operationId().equals(operation)).findFirst().orElseThrow(() -> new IllegalStateException("Missing prepared replication purge"));
        if (fence.committed()) return;
        for (var entry : entries) {
            if (!operation.equals(entry.getPurgeOperationId())) {
                // Older tuple jobs embed the complete database catalog, including other tables.
                if (database.equals(entry.getLocalDatabaseId()) && entry.getPayloadJson() != null
                        && Set.of(ReplicationOutboxOperationType.DATA_CREATE, ReplicationOutboxOperationType.DATA_UPDATE,
                        ReplicationOutboxOperationType.DATA_DELETE).contains(entry.getOperationType()))
                    minimizeEventCatalog(entry);
                continue;
            }
            entry.setPayloadJson(null);
            entry.setLastError(null);
            entry.setCancellationReason(null);
            entry.setCancelledBy(null);
            entry.setStatus(ReplicationOutboxStatus.CANCELLED);
            entry.setNextAttemptAt(null);
            entry.setUpdatedAt(Instant.now());
        }
        fences.set(fences.indexOf(fence), new ReplicationPurgeFence(database, table, operation, true, fence.affectedSubsets(), fence.internalName()));
        writeEntries(entries);
    }


    public FileReplicationOutboxService(ObjectMapper objectMapper,
                                        @Value("${dbrepo.replication.outbox.path:/var/lib/dbrepo/replication/outbox.json}")
                                        String outboxPath) {
        this.objectMapper = objectMapper.copy().findAndRegisterModules();
        this.outboxPath = Path.of(outboxPath);
    }

    @PostConstruct
    public synchronized void initialize() {
        readEntries();
    }

    private void ensureWriterLock() throws IOException {
        if (closed) {
            throw new IllegalStateException("Replication outbox is closed");
        }
        if (writerLock != null) {
            return;
        }
        Files.createDirectories(outboxPath.toAbsolutePath().getParent());
        final FileChannel candidate = FileChannel.open(outboxPath.resolveSibling(outboxPath.getFileName() + ".lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            final FileLock acquired = candidate.tryLock();
            if (acquired == null) {
                throw new IllegalStateException("Another process owns the replication outbox: " + outboxPath);
            }
            writerLock = acquired;
            lockChannel = candidate;
        } catch (IOException | RuntimeException e) {
            candidate.close();
            throw e;
        }
    }

    @Override
    @PreDestroy
    public synchronized void close() throws IOException {
        closed = true;
        if (lockChannel != null) {
            lockChannel.close();
        }
    }

    @Override
    public synchronized ReplicationOutboxEntry enqueue(ReplicationOutboxOperationType operationType,
                                                       String targetSiteUrl, HttpMethod httpMethod, Object payload,
                                                       UUID localDatabaseId, UUID localTableId, UUID remoteDatabaseId,
                                                       UUID remoteTableId, String lastError) {
        return enqueue(operationType, targetSiteUrl, httpMethod, payload, localDatabaseId, localTableId,
                remoteDatabaseId, remoteTableId, lastError, null, null);
    }

    @Override
    public synchronized ReplicationOutboxEntry enqueue(ReplicationOutboxOperationType operationType,
                                                       String targetSiteUrl, HttpMethod httpMethod, Object payload,
                                                       UUID localDatabaseId, UUID localTableId, UUID remoteDatabaseId,
                                                       UUID remoteTableId, String lastError, UUID sourceDatabaseId, UUID sourceTableId) {
        final Instant now = Instant.now();
        final ReplicationOutboxEntry entry = ReplicationOutboxEntry.builder()
                .id(UUID.randomUUID())
                .operationType(operationType)
                .status(ReplicationOutboxStatus.PENDING)
                .targetSiteUrl(targetSiteUrl)
                .httpMethod(httpMethod.name())
                .localDatabaseId(localDatabaseId)
                .localTableId(localTableId)
                .sourceDatabaseId(sourceDatabaseId)
                .sourceTableId(sourceTableId)
                .remoteDatabaseId(remoteDatabaseId)
                .remoteTableId(remoteTableId)
                .payloadJson(writePayload(payload))
                .attempts(0)
                .lastError(lastError)
                .createdAt(now)
                .updatedAt(now)
                .nextAttemptAt(now)
                .build();
        final List<ReplicationOutboxEntry> entries = readEntries();
        requireEnqueueAllowed(entry);
        entries.add(entry);
        writeEntries(entries);
        return entry;
    }

    @Override
    public synchronized void enqueueAll(List<ReplicationOutboxEntry> requested) {
        final List<ReplicationOutboxEntry> entries = readEntries();
        boolean changed = false;
        for (ReplicationOutboxEntry entry : requested) {
            final var existing = entries.stream().filter(e -> e.getId().equals(entry.getId())).findFirst();
            if (existing.isPresent()) {
                final var stored = existing.get();
                if (stored.getOperationType() != entry.getOperationType()
                        || !java.util.Objects.equals(stored.getTargetSiteUrl(), entry.getTargetSiteUrl())
                        || !java.util.Objects.equals(stored.getLocalDatabaseId(), entry.getLocalDatabaseId())
                        || !java.util.Objects.equals(stored.getLocalTableId(), entry.getLocalTableId())
                        || !dependencies(stored).equals(dependencies(entry))
                        || entry.getOperationType() == ReplicationOutboxOperationType.TOMBSTONE_INSTALL
                        && !java.util.Objects.equals(stored.getPayloadJson(), entry.getPayloadJson())) {
                    throw new IllegalArgumentException("Bootstrap job identity was reused for another resource");
                }
                continue;
            }
            requireEnqueueAllowed(entry);
            entries.add(entry);
            changed = true;
        }
        if (changed) writeEntries(entries);
    }

    private List<UUID> dependencies(ReplicationOutboxEntry entry) {
        return entry.getDependencies() == null ? List.of() : entry.getDependencies();
    }

    @Override
    public synchronized List<ReplicationOutboxEntry> findAll() {
        return readEntries();
    }

    @Override
    public synchronized List<ReplicationOutboxEntry> findDue(Instant now, int limit) {
        return readEntries().stream()
                .filter(entry -> entry.getPurgeOperationId() == null)
                .filter(entry -> entry.getLocalTableId() != null || !hasPreparedPurge(entry.getLocalDatabaseId()))
                .filter(entry -> ReplicationOutboxStatus.PENDING.equals(entry.getStatus())
                        || (ReplicationOutboxStatus.FAILED.equals(entry.getStatus())
                        && entry.getNextAttemptAt() != null))
                .filter(entry -> entry.getNextAttemptAt() == null || !entry.getNextAttemptAt().isAfter(now))
                .sorted(Comparator.comparing(ReplicationOutboxEntry::getNextAttemptAt,
                        Comparator.nullsFirst(Comparator.naturalOrder())))
                .limit(limit)
                .toList();
    }

    @Override
    public synchronized Optional<ReplicationOutboxEntry> findById(UUID id) {
        return readEntries().stream()
                .filter(entry -> id.equals(entry.getId()))
                .findFirst();
    }

    @Override
    public synchronized ReplicationOutboxEntry cancel(UUID id, String reason, String actor) {
        if (reason == null || reason.isBlank() || reason.length() > 2000) {
            throw new IllegalArgumentException("Cancellation requires a reason of 1 to 2000 characters");
        }
        if (actor == null || actor.isBlank()) {
            throw new IllegalArgumentException("Cancellation requires an authenticated operator");
        }
        final List<ReplicationOutboxEntry> entries = readEntries();
        final ReplicationOutboxEntry entry = entries.stream().filter(candidate -> id.equals(candidate.getId()))
                .findFirst().orElseThrow(() -> new NoSuchElementException("Replication outbox entry not found"));
        if (entry.getPurgeOperationId() != null) throw new IllegalStateException("Replication purge owns this entry");
        if (entry.getStatus() == ReplicationOutboxStatus.SUCCEEDED) {
            throw new IllegalStateException("A successful replication operation cannot be cancelled");
        }
        if (entry.getStatus() == ReplicationOutboxStatus.CANCELLED) {
            return entry;
        }
        final Instant now = Instant.now();
        entry.setStatus(ReplicationOutboxStatus.CANCELLED);
        entry.setCancelledAt(now);
        entry.setCancelledBy(actor);
        entry.setCancellationReason(reason.strip());
        entry.setUpdatedAt(now);
        entry.setNextAttemptAt(null);
        writeEntries(entries);
        return entry;
    }

    @Override
    public synchronized void markSucceeded(UUID id) {
        update(id, entry -> {
            entry.setStatus(ReplicationOutboxStatus.SUCCEEDED);
            entry.setUpdatedAt(Instant.now());
            entry.setNextAttemptAt(null);
        });
    }

    @Override
    public synchronized boolean bindSnapshotCheckpoint(UUID id, String expectedPayload, Object capturedRequest) {
        final List<ReplicationOutboxEntry> entries = readEntries();
        final var entry = entries.stream().filter(candidate -> id.equals(candidate.getId())
                && candidate.getPurgeOperationId() == null
                && candidate.getOperationType() == ReplicationOutboxOperationType.HISTORY_SYNC
                && (candidate.getStatus() == ReplicationOutboxStatus.PENDING || candidate.getStatus() == ReplicationOutboxStatus.FAILED)
                && expectedPayload.equals(candidate.getPayloadJson())).findFirst();
        if (entry.isEmpty()) return false;
        try {
            entry.get().setPayloadJson(objectMapper.writeValueAsString(capturedRequest));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to encode snapshot checkpoint", e);
        }
        writeEntries(entries);
        return true;
    }

    @Override
    public synchronized void defer(UUID id, String reason, Duration retryDelay) {
        defer(id, reason, retryDelay, 20);
    }

    @Override
    public synchronized void markFailed(UUID id, String error, Duration retryDelay, int maxAttempts) {
        markFailed(id, error, retryDelay, maxAttempts, false);
    }

    @Override
    public synchronized void markFailed(UUID id, String error, Duration retryDelay, int maxAttempts,
                                        boolean recoverable) {
        update(id, entry -> {
            final int attempts = entry.getAttempts() == Integer.MAX_VALUE
                    ? Integer.MAX_VALUE : entry.getAttempts() + 1;
            entry.setAttempts(attempts);
            entry.setLastError(error);
            entry.setUpdatedAt(Instant.now());
            if (attempts >= Math.max(1, maxAttempts) || entry.getStatus() == ReplicationOutboxStatus.FAILED) {
                entry.setStatus(ReplicationOutboxStatus.FAILED);
                entry.setNextAttemptAt(recoverable ? Instant.now().plus(retryDelay) : null);
                return;
            }
            entry.setStatus(ReplicationOutboxStatus.PENDING);
            entry.setNextAttemptAt(Instant.now().plus(retryDelay));
        });
    }

    private void update(UUID id, EntryUpdater updater) {
        final List<ReplicationOutboxEntry> entries = readEntries();
        entries.stream()
                .filter(entry -> id.equals(entry.getId()) && entry.getPurgeOperationId() == null)
                .filter(entry -> entry.getStatus() == ReplicationOutboxStatus.PENDING
                        || entry.getStatus() == ReplicationOutboxStatus.FAILED)
                .findFirst()
                .ifPresent(updater::update);
        writeEntries(entries);
    }

    private List<ReplicationOutboxEntry> readEntries() {
        fenceSnapshot = null;
        try {
            ensureWriterLock();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to lock replication outbox " + outboxPath, e);
        }
        try (var input = Files.newInputStream(outboxPath); var parser = objectMapper.createParser(input)) {
            persisted = true;
            final var firstToken = parser.nextToken();
            final List<ReplicationOutboxEntry> entries;
            if (firstToken == com.fasterxml.jackson.core.JsonToken.START_ARRAY) {
                entries = objectMapper.readValue(parser, ENTRY_LIST);
                fences = new ArrayList<>();
            } else {
                if (firstToken != com.fasterxml.jackson.core.JsonToken.START_OBJECT) throw new IOException("Missing outbox state");
                final State state = objectMapper.readValue(parser, State.class);
                if (state.version() != 2 || state.fences() == null || state.fences().contains(null))
                    throw new IOException("Invalid replication outbox state");
                entries = state.entries();
                fences = new ArrayList<>(state.fences());
            }
            if (entries == null || entries.contains(null)) {
                throw new IOException("Replication outbox must contain an array of entries");
            }
            fenceSnapshot = List.copyOf(fences);
            return entries;
        } catch (NoSuchFileException e) {
            if (persisted) {
                throw new UncheckedIOException("Replication outbox disappeared while the service was running", e);
            }
            fences = new ArrayList<>();
            fenceSnapshot = List.of();
            return new ArrayList<>();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read replication outbox " + outboxPath, e);
        }
    }

    private void writeEntries(List<ReplicationOutboxEntry> entries) {
        fenceSnapshot = null;
        try {
            final Path parent = outboxPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            final Path tmp = outboxPath.resolveSibling(outboxPath.getFileName() + ".tmp");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), fences.isEmpty() ? entries : new State(2, entries, fences));
            try (var channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            Files.move(tmp, outboxPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            persisted = true;
            try (var directory = FileChannel.open(outboxPath.toAbsolutePath().getParent(), StandardOpenOption.READ)) {
                directory.force(true);
            }
            fenceSnapshot = List.copyOf(fences);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write replication outbox " + outboxPath, e);
        }
    }

    private String writePayload(Object payload) {
        try {
            return payload == null ? null : objectMapper.writeValueAsString(payload);
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to serialize replication outbox payload", e);
        }
    }

    private interface EntryUpdater {
        void update(ReplicationOutboxEntry entry);
    }
}
