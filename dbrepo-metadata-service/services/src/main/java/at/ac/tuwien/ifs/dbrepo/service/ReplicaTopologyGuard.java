package at.ac.tuwien.ifs.dbrepo.service;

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
        if (purgeJobs.existsByDatabaseIdAndStatus(databaseId, TablePurgeJob.Status.COMPLETED)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Peer replication cannot transfer table purge tombstones");
        }
        return database;
    }
}
