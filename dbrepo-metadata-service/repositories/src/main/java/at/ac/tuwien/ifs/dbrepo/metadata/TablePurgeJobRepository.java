package at.ac.tuwien.ifs.dbrepo.metadata;

import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TablePurgeJobRepository extends JpaRepository<TablePurgeJob, UUID> {
    Optional<TablePurgeJob> findByDatabaseIdAndTableId(UUID databaseId, UUID tableId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from TablePurgeJob j where j.tableId = :id")
    Optional<TablePurgeJob> lockByTableId(@Param("id") UUID id);

    @Query("select j.tableId from TablePurgeJob j where j.nextAttemptAt <= :now order by j.nextAttemptAt, j.tableId")
    List<UUID> findDue(@Param("now") Instant now, Pageable page);

    @Query("select (count(j) > 0) from TablePurgeJob j where j.databaseId = :id and j.nextAttemptAt is not null")
    boolean hasActiveInDatabase(@Param("id") UUID databaseId);

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("""
            select j from TablePurgeJob j where j.databaseId = :id
               and (j.nextAttemptAt is not null
                    or (j.completedAt is not null and :queryId member of j.affectedSubsets))
            order by j.tableId
            """)
    List<TablePurgeJob> lockBlockingCitation(@Param("id") UUID databaseId, @Param("queryId") UUID queryId);

    List<TablePurgeJob> findByDatabaseIdAndStatusOrderByTableId(UUID databaseId, TablePurgeJob.Status status);

    @Query("""
            select (count(j)>0) from TablePurgeJob j where j.databaseId = :db
            and (j.tableId = :sourceTable or j.originTableId = :sourceTable or lower(j.physicalName) = lower(:name))
            and (j.completedAt is not null or j.nextAttemptAt is not null)
            """)
    boolean reservesReplicaTable(@Param("db") UUID databaseId, @Param("sourceTable") UUID sourceTableId,
                                 @Param("name") String internalName);

    Optional<TablePurgeJob> findByDatabaseIdAndOriginDatabaseIdAndOriginTableId(
            UUID databaseId, UUID originDatabaseId, UUID originTableId);

    boolean existsByDatabaseIdAndStatus(UUID databaseId, TablePurgeJob.Status status);
}
