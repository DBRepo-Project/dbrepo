package at.ac.tuwien.ifs.dbrepo.service.outbox;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Stored in the same atomic outbox generation as the entries it fences. */
public record ReplicationPurgeFence(UUID databaseId, UUID tableId, UUID operationId,
                                    boolean committed, Set<UUID> affectedSubsets, String internalName) {
    public ReplicationPurgeFence(UUID databaseId, UUID tableId, UUID operationId,
                                 boolean committed, Set<UUID> affectedSubsets) {
        this(databaseId, tableId, operationId, committed, affectedSubsets, null);
    }

    public static boolean coversForeignKey(String internalName, String referencedTable) {
        return internalName == null || referencedTable == null || !referencedTable.matches("[a-zA-Z0-9_]{1,64}")
                || internalName.equalsIgnoreCase(referencedTable);
    }

    public ReplicationPurgeFence {
        Objects.requireNonNull(databaseId);
        Objects.requireNonNull(tableId);
        Objects.requireNonNull(operationId);
        affectedSubsets = Set.copyOf(affectedSubsets);
    }
}
