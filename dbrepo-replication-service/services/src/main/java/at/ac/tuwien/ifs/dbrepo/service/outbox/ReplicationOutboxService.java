package at.ac.tuwien.ifs.dbrepo.service.outbox;

import org.springframework.http.HttpMethod;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ReplicationOutboxService {

    List<ReplicationPurgeFence> purgeFences();

    List<String> purgeBlockers(UUID database, UUID table, String internalName);

    void preparePurge(UUID database, UUID table, UUID operation, java.util.Set<UUID> affectedSubsets, String internalName);

    void commitPurge(UUID database, UUID table, UUID operation);

    default boolean isPurgeFenced(UUID database, UUID table) {
        var fences = purgeFences();
        for (int i = 0; i < fences.size(); i++) {
            var f = fences.get(i);
            if (f.databaseId().equals(database) && f.tableId().equals(table)) return true;
        }
        return false;
    }

    default boolean hasPreparedPurge(UUID database) {
        return purgeFences().stream().anyMatch(f -> f.databaseId().equals(database) && !f.committed());
    }

    default boolean isPurgeCommitted(UUID database, UUID table) {
        return purgeFences().stream().anyMatch(f -> f.databaseId().equals(database) && f.tableId().equals(table) && f.committed());
    }

    void enqueueAll(List<ReplicationOutboxEntry> entries);

    ReplicationOutboxEntry enqueue(ReplicationOutboxOperationType operationType, String targetSiteUrl,
                                   HttpMethod httpMethod, Object payload, UUID localDatabaseId, UUID localTableId,
                                   UUID remoteDatabaseId, UUID remoteTableId, String lastError);

    ReplicationOutboxEntry enqueue(ReplicationOutboxOperationType operationType, String targetSiteUrl,
                                   HttpMethod httpMethod, Object payload, UUID localDatabaseId, UUID localTableId,
                                   UUID remoteDatabaseId, UUID remoteTableId, String lastError, UUID sourceDatabaseId, UUID sourceTableId);

    List<ReplicationOutboxEntry> findAll();

    List<ReplicationOutboxEntry> findDue(Instant now, int limit);

    Optional<ReplicationOutboxEntry> findById(UUID id);

    ReplicationOutboxEntry cancel(UUID id, String reason, String actor);

    boolean bindSnapshotCheckpoint(UUID id, String expectedPayload, Object capturedRequest);

    void markSucceeded(UUID id);

    void defer(UUID id, String reason, Duration retryDelay);

    default void defer(UUID id, String reason, Duration retryDelay, int maxAttempts) {
        markFailed(id, reason, retryDelay, maxAttempts, true);
    }

    void markFailed(UUID id, String error, Duration retryDelay, int maxAttempts);

    void markFailed(UUID id, String error, Duration retryDelay, int maxAttempts, boolean recoverable);
}
