package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.api.replication.DatabaseBootstrapDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TablePurgeJobRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ReplicaTopologyGuard {
    private final DatabaseRepository databases;
    private final TablePurgeJobRepository purgeJobs;

    // Take the purge coordinator's database lock before the transaction's first consistent read.
    @Transactional(propagation = Propagation.MANDATORY)
    public Database lock(UUID databaseId) {
        var database = databases.findForUpdateById(databaseId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Database not found"));
        if (purgeJobs.hasActiveInDatabase(databaseId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A table purge is in progress");
        }
        return database;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireTableCreateAllowed(UUID databaseId, UUID sourceTableId, String name) {
        lock(databaseId);
        if (purgeJobs.reservesReplicaTable(databaseId, sourceTableId, name)) {
            throw new ResponseStatusException(HttpStatus.GONE, "Physical table data is permanently unavailable");
        }
    }

    public List<DatabaseBootstrapDto.Tombstone> tombstones(Database database) {
        return purgeJobs.findByDatabaseIdAndStatusOrderByTableId(database.getId(), TablePurgeJob.Status.COMPLETED)
                .stream().map(j -> tombstone(database, j)).toList();
    }

    static DatabaseBootstrapDto.Tombstone tombstone(Database database, TablePurgeJob job) {
        var table = database.getTables().stream().filter(t -> t.getId().equals(job.getTableId()))
                .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Missing archived table identity"));
        if (table.getArchivedAt() == null || table.getInternalName() == null || job.getCompletedAt() == null
                || job.getPhysicalId() == null || job.getPhysicalId() <= 0
                || job.getPhysicalName() != null && !job.getPhysicalName().equals(table.getInternalName())
                || job.getOriginTableId() != null && !job.getOriginTableId().equals(job.getTableId())
                || job.getOriginDatabaseId() != null && !job.getOriginDatabaseId().equals(database.getId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Completed purge identity cannot be verified");
        }
        return new DatabaseBootstrapDto.Tombstone(job.getOperationId(), database.getId(), job.getTableId(), table.getInternalName());
    }
}
