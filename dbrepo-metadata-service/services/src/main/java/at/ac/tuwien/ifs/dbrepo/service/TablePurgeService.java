package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TablePurgeJobRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TableRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob.Status;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TablePurgeService {
    private final DatabaseRepository databases;
    private final TableRepository tables;
    private final PurgeRoster roster;
    private final TablePurgeJobRepository jobs;

    @Transactional
    public TablePurgeJob request(UUID databaseId, UUID tableId, String username, String reason)
            throws TableNotFoundException {
        // Use the same lock order as identifier publication and replica creation.
        final var db = databases.findForUpdateById(databaseId).orElseThrow(() -> new TableNotFoundException("Unknown database"));
        final var table = tables.lockForPurge(tableId)
                .filter(t -> databaseId.equals(t.getTdbid()))
                .orElseThrow(() -> new TableNotFoundException("Unknown table in database"));
        roster.requirePrimary(db, table);
        if (table.getArchivedAt() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Archive the table before requesting a purge");
        }
        final var existing = jobs.lockByTableId(tableId);
        if (existing.isEmpty()) {
            final var requested = new TablePurgeJob(databaseId, tableId, username, reason.strip());
            roster.initialize(requested, db, table);
            return jobs.save(requested);
        }
        final var job = existing.get();
        if (!job.getReason().equals(reason.strip())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A request with another reason already exists");
        }
        if (job.getStatus() == Status.BLOCKED) {
            roster.initialize(job, db, table);
        }
        return job;
    }

    public record Authorization(@JsonProperty("operation_id") UUID operationId, boolean committed,
                                @JsonProperty("physical_id") Long physicalId,
                                @JsonProperty("affected_subsets") Set<UUID> affectedSubsets,
                                @JsonProperty("prepared_authorized") boolean preparedAuthorized,
                                @JsonProperty("internal_name") String internalName) {}

    @Transactional(readOnly = true)
    public Authorization authorization(UUID databaseId, UUID tableId) {
        final var job = status(databaseId, tableId);
        final var phase = job.getStatus();
        boolean prepared = phase == Status.FENCING || phase == Status.PREPARED || phase == Status.COMMITTING
                || phase == Status.COMPLETED && job.getCoordinatorSite() != null && job.getPhysicalId() != null;
        boolean committed = phase == Status.AUTHORIZED || phase == Status.COMMITTING
                || (phase == Status.COMPLETED && job.getCoordinatorSite() != null);
        return new Authorization(job.getOperationId(), committed, job.getPhysicalId(),
                Set.copyOf(job.getAffectedSubsets()), prepared, job.getPhysicalName());
    }

    @Transactional(readOnly = true)
    public TablePurgeJob status(UUID databaseId, UUID tableId) {
        return jobs.findByDatabaseIdAndTableId(databaseId, tableId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No purge request"));
    }
}
