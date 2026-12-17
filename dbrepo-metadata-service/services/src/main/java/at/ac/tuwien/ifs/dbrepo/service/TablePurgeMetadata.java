package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.View;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicationCreation;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.ReplicationNotificationOutbox;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.ReplicationNotificationStatus;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.ReplicationNotificationType;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.Table;
import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.IdentifierType;
import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationSites;
import at.ac.tuwien.ifs.dbrepo.metadata.IdentifierRepository;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class TablePurgeMetadata {
    public record Replica(String site, UUID remoteId) {}

    public record SubsetCitation(UUID identifierId, UUID queryId) {}

    public record Snapshot(UUID databaseId, UUID tableId, String tableName, Instant archivedAt, String localSite,
                           String databaseOrigin, String tableOrigin, boolean replica, List<Replica> databaseReplicas,
                           List<Replica> tableReplicas, List<UUID> tableIdentifierIds, List<UUID> candidateIdentifierIds,
                           List<SubsetCitation> subsetCitations, List<UUID> candidateViewIds, List<UUID> incomingForeignKeyIds,
                           List<UUID> replicationNotificationIds, List<UUID> replicationCreationIds) {}

    private final EntityManager metadata;
    private final IdentifierRepository identifiers;
    private final String localSite;
    private final ObjectMapper json;

    public TablePurgeMetadata(EntityManager metadata, IdentifierRepository identifiers,
                              @Value("${dbrepo.baseUrl}") String localSite, ObjectMapper json) {
        this.metadata = metadata;
        this.identifiers = identifiers;
        this.localSite = localSite;
        this.json = json;
    }

    @Transactional(readOnly = true)
    public Snapshot inspect(UUID databaseId, UUID tableId) throws TableNotFoundException {
        final Table table = metadata.find(Table.class, tableId);
        if (table == null || !databaseId.equals(table.getTdbid())) {
            throw new TableNotFoundException("Table does not belong to the requested database");
        }
        final Database database = table.getDatabase();
        final List<UUID> direct = new ArrayList<>();
        final List<UUID> candidates = new ArrayList<>();
        final List<SubsetCitation> subsetCitations = new ArrayList<>();
        for (var identifier : identifiers.findByDatabaseId(databaseId)) {
            if (identifier.getType() == IdentifierType.TABLE && tableId.equals(identifier.getTableId())) {
                direct.add(identifier.getId());
            } else if (identifier.getType() == IdentifierType.SUBSET && identifier.getQueryId() != null) {
                subsetCitations.add(new SubsetCitation(identifier.getId(), identifier.getQueryId()));
            } else if (identifier.getType() != IdentifierType.TABLE || identifier.getTableId() == null) {
                candidates.add(identifier.getId());
            }
        }
        final List<UUID> incoming = metadata.createQuery("""
                        select fk.id from ForeignKey fk where fk.referencedTable.id = :id and fk.table.id <> :id
                        order by fk.id
                        """, UUID.class)
                .setParameter("id", tableId).getResultList();
        // Legacy deliveries whose aggregate is gone cannot be attributed to another database.
        final List<UUID> notifications = metadata.createQuery("""
                        select n.id from ReplicationNotificationOutbox n
                        where n.aggregateId is null or n.aggregateId in (:db, :table)
                           or n.aggregateId in (select t.id from Table t where t.tdbid = :db)
                           or n.aggregateId in (select v.id from View v where v.database.id = :db)
                           or (not exists (select d.id from Database d where d.id = n.aggregateId)
                               and not exists (select t.id from Table t where t.id = n.aggregateId)
                               and not exists (select v.id from View v where v.id = n.aggregateId))
                        order by n.id
                        """, UUID.class)
                .setParameter("db", databaseId).setParameter("table", tableId).getResultList();
        final List<UUID> creations = metadata.createQuery("""
                        select c.id from ReplicationCreation c where c.id in (:db, :table) or c.parentId = :db
                        order by c.id
                        """, UUID.class)
                .setParameter("db", databaseId).setParameter("table", tableId).getResultList();

        final boolean replica = database.isReplicaPrivate() || database.getReplicationAccessStatus() != null
                || database.getOriginOwnerSite() != null
                || ReplicationSites.isReplica(database.getCreationLocation(), localSite)
                || ReplicationSites.isReplica(table.getCreationLocation(), localSite);
        return new Snapshot(databaseId, tableId, table.getInternalName(), table.getArchivedAt(), localSite,
                database.getCreationLocation(), table.getCreationLocation(), replica,
                database.getReplicaUrls().stream().map(r -> new Replica(r.getUrl(), r.getReplicaDatabaseId())).toList(),
                table.getReplicaUrls().stream().map(r -> new Replica(r.getUrl(), r.getReplicaTableId())).toList(),
                direct.stream().sorted().toList(), candidates.stream().sorted().toList(), List.copyOf(subsetCitations),
                database.getViews().stream().map(View::getId).sorted().toList(), incoming, notifications, creations);
    }

    @Transactional(readOnly = true)
    public boolean ownsFence(UUID databaseId, UUID tableId, UUID operationId) {
        final var job = metadata.find(TablePurgeJob.class, tableId);
        return job != null && databaseId.equals(job.getDatabaseId()) && operationId.equals(job.getOperationId());
    }

    /** Successful creation reservations and notifications retain schema metadata. In-flight or unbound work
     * could still introduce an unacknowledged copy and must be reconciled before preparing the purge. */
    @Transactional(readOnly = true)
    public List<String> coordinatedHistoryBlockers(Snapshot local, Map<String, PurgeSite> sites) {
        final var blockers = new ArrayList<String>();
        for (UUID id : local.replicationNotificationIds()) {
            final var notice = metadata.find(ReplicationNotificationOutbox.class, id);
            if (!notificationCovered(notice, local, sites)) {
                blockers.add("METADATA_REPLICATION_NOTIFICATION_UNVERIFIED");
                break;
            }
        }
        for (UUID id : local.replicationCreationIds()) {
            final var intent = metadata.find(ReplicationCreation.class, id);
            if (intent == null || !creationMaterialized(intent, local)) {
                blockers.add("METADATA_REPLICATION_CREATION_UNVERIFIED");
                break;
            }
        }
        return blockers;
    }

    private boolean creationMaterialized(ReplicationCreation intent, Snapshot local) {
        if ("DATABASE".equals(intent.getKind()) && local.databaseId().equals(intent.getId())) {
            final var database = metadata.find(Database.class, intent.getId());
            return database != null && database.getContainer().getId().equals(intent.getParentId())
                    && database.getInternalName().equals(intent.getPhysicalName());
        }
        if ("TABLE".equals(intent.getKind()) && local.databaseId().equals(intent.getParentId())) {
            final var table = metadata.find(Table.class, intent.getId());
            return table != null && local.databaseId().equals(table.getTdbid())
                    && table.getInternalName().equals(intent.getPhysicalName());
        }
        return false;
    }

    private boolean notificationCovered(ReplicationNotificationOutbox notice, Snapshot local, Map<String, PurgeSite> sites) {
        if (notice == null || notice.getStatus() != ReplicationNotificationStatus.SUCCEEDED || notice.getAggregateId() == null
                || notice.getNotificationType() == null || notice.getPayload() == null) return false;
        final String path = switch (notice.getNotificationType()) {
            case DATABASE_PREPARE -> "/api/replication/database/" + local.databaseId() + "/prepare";
            case DATABASE_BOOTSTRAP -> "/api/replication/database/bootstrap";
            case DATABASE_CREATE -> "/api/replication/database";
            case TABLE_CREATE, TABLE_DELETE -> "/api/replication/table";
            case VIEW_CREATE -> "/api/replication/view";
        };
        final String method = notice.getNotificationType() == ReplicationNotificationType.TABLE_DELETE
                ? "DELETE" : "POST";
        if (!path.equals(notice.getPath()) || !method.equals(notice.getHttpMethod())) return false;
        final UUID aggregate = notice.getAggregateId();
        try {
            final JsonNode payload = json.readTree(notice.getPayload());
            if (payload == null || !payload.isObject()) return false;
            return switch (notice.getNotificationType()) {
                case DATABASE_PREPARE -> aggregate.equals(local.databaseId()) && member(sites, payload.get("replica_url")) != null;
                case DATABASE_CREATE -> aggregate.equals(local.databaseId()) && databaseCreateCovered(payload, local, sites);
                case DATABASE_BOOTSTRAP -> aggregate.equals(local.databaseId()) && member(sites, payload.get("targetSite")) != null
                        && databaseCreateCovered(payload.path("database"), local, sites);
                case TABLE_CREATE -> tableBelongsTo(aggregate, local) && sameId(aggregate, payload.path("creationId"))
                        && sameId(local.databaseId(), payload.path("databaseId")) && replicasCovered(payload.path("replicas"), sites);
                case TABLE_DELETE -> tableBelongsTo(aggregate, local) && sameId(aggregate, payload.path("tableId"))
                        && sameId(local.databaseId(), payload.path("databaseId"))
                        && deleteMappingsCovered(payload, sites, aggregate.equals(local.tableId()));
                case VIEW_CREATE -> {
                    final var view = metadata.find(View.class, aggregate);
                    yield view != null && local.databaseId().equals(view.getDatabase().getId())
                            && sameId(aggregate, payload.path("creationId")) && sameId(local.databaseId(), payload.path("databaseId"))
                            && replicasCovered(payload.path("replicas"), sites);
                }
            };
        } catch (IllegalArgumentException | JsonProcessingException invalid) {
            return false;
        }
    }

    private boolean tableBelongsTo(UUID id, Snapshot local) {
        final var table = metadata.find(Table.class, id);
        return table != null && local.databaseId().equals(table.getTdbid());
    }

    private static boolean databaseCreateCovered(JsonNode payload, Snapshot local, Map<String, PurgeSite> sites) {
        if (!sameId(local.databaseId(), payload.path("creationId"))) return false;
        final var replicas = payload.path("createDatabaseDto").path("replica_urls");
        if (!replicas.isArray() || replicas.isEmpty()) return false;
        for (var url : replicas) if (member(sites, url) == null) return false;
        return true;
    }

    private static boolean replicasCovered(JsonNode replicas, Map<String, PurgeSite> sites) {
        if (!replicas.isArray() || replicas.isEmpty()) return false;
        for (var replica : replicas) {
            final var site = member(sites, replica.get("url"));
            if (site == null || (replica.hasNonNull("replicaDatabaseId") && !sameId(site.getSiteDatabaseId(), replica.get("replicaDatabaseId")))) return false;
        }
        return true;
    }

    private static boolean deleteMappingsCovered(JsonNode payload, Map<String, PurgeSite> sites, boolean targetTable) {
        final JsonNode databases = payload.path("databaseReplicaIds"), tables = payload.path("tableReplicaIds");
        if (!databases.isObject() || !tables.isObject() || databases.isEmpty() || databases.size() != tables.size()) return false;
        for (var entries = databases.fields(); entries.hasNext();) {
            final var entry = entries.next();
            final String key = entry.getKey();
            final var site = sites.get(TablePurgePreflightService.canonical(key));
            if (site == null || !sameId(site.getSiteDatabaseId(), entry.getValue()) || !tables.hasNonNull(key)) return false;
            final String remote = tables.get(key).asText("");
            final UUID tableId = UUID.fromString(remote);
            if (!tableId.toString().equalsIgnoreCase(remote) || targetTable != site.getSiteTableId().equals(tableId)) return false;
        }
        return true;
    }

    private static boolean sameId(UUID id, JsonNode node) {
        return node != null && id.toString().equalsIgnoreCase(node.textValue());
    }

    private static PurgeSite member(Map<String, PurgeSite> sites, JsonNode node) {
        return node == null ? null : sites.get(TablePurgePreflightService.canonical(node.textValue()));
    }
}
