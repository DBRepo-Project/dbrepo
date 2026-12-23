package at.ac.tuwien.ifs.dbrepo.core.api.replication;

import java.util.UUID;

/** Acknowledges durable erasure at the exact destination of a replication request. */
public record PurgeBootstrapReceiptDto(UUID operationId, UUID sourceDatabaseId, UUID sourceTableId,
                                       String targetSite, UUID targetDatabaseId) {}
