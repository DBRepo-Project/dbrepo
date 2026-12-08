package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.View;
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

    public TablePurgeMetadata(EntityManager metadata, IdentifierRepository identifiers,
                              @Value("${dbrepo.baseUrl}") String localSite) {
        this.metadata = metadata;
        this.identifiers = identifiers;
        this.localSite = localSite;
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
}
