package at.ac.tuwien.ifs.dbrepo.core.api.replication;

import java.util.Set;
import java.util.UUID;

/** Data Service installs these verified absent-table receipts before the replica becomes visible. */
public record PurgeBootstrapStorageDto(UUID operationId, UUID sourceDatabaseId, UUID sourceTableId,
                                       UUID targetDatabaseId, String internalName, Set<UUID> affectedSubsets) {}
