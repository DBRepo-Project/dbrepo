package at.ac.tuwien.ifs.dbrepo.service.outbox;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReplicationOutboxEntry {

    private UUID id;

    private ReplicationOutboxOperationType operationType;

    private ReplicationOutboxStatus status;

    private String targetSiteUrl;

    private String httpMethod;

    private UUID localDatabaseId;

    private UUID localTableId;

    private UUID remoteDatabaseId;

    private UUID remoteTableId;

    // A table mapping update between two other peers still belongs to the source table.
    private UUID sourceDatabaseId;
    private UUID sourceTableId;

    private UUID purgeOperationId;

    private String payloadJson;

    private List<UUID> dependencies;

    private int attempts;

    private String lastError;

    private Instant createdAt;

    private Instant updatedAt;

    private Instant nextAttemptAt;

    private Instant cancelledAt;

    private String cancelledBy;

    private String cancellationReason;
}
