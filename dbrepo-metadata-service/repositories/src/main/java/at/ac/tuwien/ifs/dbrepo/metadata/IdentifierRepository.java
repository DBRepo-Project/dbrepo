package at.ac.tuwien.ifs.dbrepo.metadata;

import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.Identifier;
import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.IdentifierType;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface IdentifierRepository extends JpaRepository<Identifier, UUID> {

    interface Identity {
        UUID getTableId();
        UUID getQueryId();
        Instant getDataUnavailableAt();
        String getDoi();
        String getDataCiteRepository();
        UUID getDatabaseId();
    }

    @Query("""
            select i.tableId as tableId, i.queryId as queryId, i.dataUnavailableAt as dataUnavailableAt, i.doi as doi,
                i.dataCiteRepository as dataCiteRepository, i.database.id as databaseId
            from Identifier i where i.id = :id
            """)
    Optional<Identity> findIdentityById(@Param("id") UUID id);

    List<Identifier> findAll();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select i from Identifier i where i.database.id = :databaseId and i.id in :ids
            and i.status = at.ac.tuwien.ifs.dbrepo.core.entity.identifier.IdentifierStatusType.PUBLISHED
            order by i.id
            """)
    List<Identifier> lockPublished(@Param("databaseId") UUID databaseId, @Param("ids") Collection<UUID> ids);

    @Query("""
            select i from Identifier i
            where i.status = at.ac.tuwien.ifs.dbrepo.core.entity.identifier.IdentifierStatusType.PUBLISHED
              and (:from is null or greatest(i.created, coalesce(i.lastModified, i.created)) >= :from)
              and (:until is null or greatest(i.created, coalesce(i.lastModified, i.created)) < :until)
            order by greatest(i.created, coalesce(i.lastModified, i.created)), i.id
            """)
    List<Identifier> findForHarvest(@Param("from") Instant from, @Param("until") Instant untilExclusive);

    /**
     * Finds identifiers by given database id.
     *
     * @param databaseId The database id.
     * @return List of matching identifiers.
     */
    List<Identifier> findByDatabaseId(UUID databaseId);

    /**
     * Finds identifiers by given database id and query id.
     *
     * @param databaseId The database id.
     * @param queryId    The query id.
     * @return List of matching identifiers.
     */
    List<Identifier> findByDatabaseIdAndQueryId(UUID databaseId, UUID queryId);

    List<Identifier> findDatabaseIdentifier(UUID databaseId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select i from Identifier i where i.database.id = :databaseId and i.queryId = :queryId
            and i.type = 'SUBSET' and i.status = 'PUBLISHED' order by i.created, i.id
            """)
    List<Identifier> lockSubsetCitations(@Param("databaseId") UUID databaseId, @Param("queryId") UUID queryId);

    List<Identifier> findSubsetIdentifier(UUID databaseId, UUID queryId);

    List<Identifier> findAllDatabaseIdentifiers();

    List<Identifier> findAllSubsetIdentifiers();

    long countByType(IdentifierType type);

    Optional<Identifier> findByDoi(String doi);

    Optional<Identifier> findEarliest();

}
