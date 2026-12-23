package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.metadata.TablePurgeJobRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob.Status;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.UUID;

@Service
public class TablePurgeWorker {
    private final TablePurgeJobRepository jobs;
    private final TablePurgePreflightService preflight;
    private final RestTemplate data;
    private final IdentifierService identifierService;

    private final DistributedPurgeWorker distributed;

    public TablePurgeWorker(TablePurgeJobRepository jobs, TablePurgePreflightService preflight,
                            @Qualifier("purgeDataRestTemplate") RestTemplate data,
                            IdentifierService identifierService, DistributedPurgeWorker distributed) {
        this.distributed = distributed;
        this.jobs = jobs;
        this.preflight = preflight;
        this.data = data;
        this.identifierService = identifierService;
    }

    @Transactional(rollbackFor = Exception.class)
    public void advance(UUID tableId) throws TableNotFoundException {
        final var job = jobs.lockByTableId(tableId).orElseThrow();
        if (job.getNextAttemptAt() == null || job.getNextAttemptAt().isAfter(Instant.now())) {
            return;
        }
        job.attempted();
        if (job.getCoordinatorSite() != null) {
            distributed.advance(job);
            return;
        }
        if (job.getStatus() == Status.QUEUED) {
            final var report = preflight.inspect(job.getDatabaseId(), tableId);
            if (!report.blockers().isEmpty()) {
                final String summary = String.join(", ", report.blockers());
                job.block(summary.substring(0, Math.min(255, summary.length())));
            } else if (job.getPhysicalId() != null && !job.getPhysicalId().equals(report.physicalId())) {
                job.block("The authorized physical table has been replaced");
            } else {
                // Commit authorization before the Data Service calls back to verify it.
                job.authorize(report.physicalId(), report.affectedSubsetIds(), report.affectedIdentifierIds());
            }
            return;
        }
        if (job.getStatus() != Status.AUTHORIZED || !erase(job)) {
            return;
        }
        final Instant completed = Instant.now();
        identifierService.markDataUnavailable(job.getDatabaseId(),
                job.getAffectedIdentifiers(), completed);
        job.complete(completed);
    }

    private boolean erase(TablePurgeJob job) {
        try {
            final var response = data.exchange("/api/v1/database/{db}/table/{table}/purge?operationId={op}",
                    HttpMethod.DELETE, HttpEntity.EMPTY, Void.class,
                    job.getDatabaseId(), job.getTableId(), job.getOperationId());
            if (response.getStatusCode() == HttpStatus.NO_CONTENT) {
                return true;
            }
            job.retry("Awaiting Data Service confirmation");
        } catch (HttpClientErrorException.Conflict e) {
            job.block("Data Service refused the purge. Inspect the preflight report before retrying.");
        } catch (RestClientException e) {
            // The DROP may have committed even if the response was lost. Replay the same operation.
            job.retry("Data Service confirmation unavailable");
        }
        return false;
    }
}
