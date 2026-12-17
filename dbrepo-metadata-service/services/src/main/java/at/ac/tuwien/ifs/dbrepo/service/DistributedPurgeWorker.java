package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationSites;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite.Phase;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob.Status;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Set;
import java.util.Objects;

@Service
public class DistributedPurgeWorker {
    private final TablePurgePreflightService preflight;
    private final DistributedPurgePeers peers;
    private final RestTemplate data;
    private final RestTemplate replication;
    private final IdentifierService identifiers;
    private final String baseUrl;

    public DistributedPurgeWorker(TablePurgePreflightService preflight, DistributedPurgePeers peers,
                                  @Qualifier("purgeDataRestTemplate") RestTemplate data,
                                  @Qualifier("purgeReplicationRestTemplate") RestTemplate replication,
                                  IdentifierService identifiers, @Value("${dbrepo.baseUrl}") String baseUrl) {
        this.preflight = preflight;
        this.peers = peers;
        this.data = data;
        this.replication = replication;
        this.identifiers = identifiers;
        this.baseUrl = baseUrl;
    }

    // TablePurgeWorker locks the job for each step. A grant always commits in an earlier
    // transaction than the HTTP call that uses it, including after a lost response.
    void advance(TablePurgeJob job) throws TableNotFoundException {
        var local = job.getSites().stream()
                .filter(s -> job.getDatabaseId().equals(s.getSiteDatabaseId())
                        && job.getTableId().equals(s.getSiteTableId())
                        && !ReplicationSites.isReplica(s.getSite(), baseUrl))
                .findFirst().orElseThrow(() -> new IllegalStateException("Local site is missing from the purge roster"));
        boolean primary = local.getSite().equals(job.getCoordinatorSite());
        boolean peersVerified = !primary || refreshParticipants(job, local);
        try {
            switch (job.getStatus()) {
                case INVENTORY -> inspect(job, local);
                case FENCING -> {
                    // A subset may have arrived after inventory but before Data installed its fence.
                    if (job.getLastError() != null && !inspect(job, local)) return;
                    deliver(job, true);
                    var sealed = preflight.inspectCoordinated(job.getDatabaseId(), job.getTableId(), job.getSites());
                    if (!sealed.blockers().isEmpty() || !Objects.equals(job.getPhysicalId(), sealed.physicalId())
                            || !job.getAffectedSubsets().equals(Set.copyOf(sealed.affectedSubsetIds()))
                            || !job.getAffectedIdentifiers().equals(Set.copyOf(sealed.affectedIdentifierIds()))) {
                        local.acknowledge(Phase.WAITING, sealed.blockers().isEmpty()
                                ? "Inventory changed during preparation" : String.join(", ", sealed.blockers()));
                        job.retry(local.getDetail());
                        return;
                    }
                    local.acknowledge(Phase.PREPARED, null);
                    job.advance(Status.PREPARED);
                }
                case PREPARED -> {
                    boolean canCommit = primary ? peersVerified && job.getSites().stream().allMatch(s -> s.getPhase() == Phase.PREPARED)
                            : peers.committed(job);
                    if (canCommit) job.advance(Status.COMMITTING);
                    else job.retry(primary ? "Waiting for all sites to prepare" : "Waiting for the primary's decision");
                }
                case COMMITTING -> {
                    if (local.getPhase() != Phase.COMPLETED) {
                        deliver(job, false);
                        identifiers.markDataUnavailable(job.getDatabaseId(), job.getAffectedIdentifiers(), Instant.now());
                        local.acknowledge(Phase.COMPLETED, null);
                    }
                    if (!primary || job.getSites().stream().allMatch(s -> s.getPhase() == Phase.COMPLETED)) {
                        job.complete(Instant.now());
                    } else {
                        job.retry("Waiting for all sites to confirm erasure");
                    }
                }
                default -> throw new IllegalStateException("Unexpected distributed purge phase");
            }
        } catch (RestClientException | ResponseStatusException ex) {
            local.acknowledge(local.getPhase(), diagnostic(ex, "Awaiting confirmation in phase " + job.getStatus()));
            job.retry(local.getDetail());
        }
    }

    private boolean inspect(TablePurgeJob job, PurgeSite local) throws TableNotFoundException {
        var inventory = preflight.inspectCoordinated(job.getDatabaseId(), job.getTableId(), job.getSites());
        // A legacy DBRepo replication login can have the stock SQL writer grant on its own
        // replica schema. Data verifies provenance and reconciles this grant during prepare.
        // The second inventory under the fence must have no remaining blockers.
        var blockers = inventory.blockers().stream()
                .filter(code -> !"DATA_managed_replica_sql_grant".equals(code)).toList();
        if (!blockers.isEmpty()) {
            local.acknowledge(Phase.WAITING, String.join(", ", blockers));
            job.retry(local.getDetail());
            return false;
        }
        if (job.getStatus() == Status.FENCING) {
            if (!Objects.equals(job.getPhysicalId(), inventory.physicalId())
                    || !inventory.affectedSubsetIds().containsAll(job.getAffectedSubsets())
                    || !inventory.affectedIdentifierIds().containsAll(job.getAffectedIdentifiers())) {
                local.acknowledge(Phase.WAITING, "Purge inventory lost an authorized dependency or changed table identity");
                job.retry(local.getDetail());
                return false;
            }
            if (job.getAffectedSubsets().equals(Set.copyOf(inventory.affectedSubsetIds()))
                    && job.getAffectedIdentifiers().equals(Set.copyOf(inventory.affectedIdentifierIds()))) return true;
        }
        job.authorize(inventory.physicalId(), inventory.affectedSubsetIds(), inventory.affectedIdentifierIds());
        job.advance(Status.FENCING);
        return false; // Commit the updated grant before either participant reads it.
    }

    private boolean refreshParticipants(TablePurgeJob job, PurgeSite local) {
        boolean verified = true;
        for (var site : job.getSites()) {
            if (site == local || site.getPhase() == Phase.COMPLETED) continue;
            try {
                var ack = peers.status(job, site);
                if (ack.phase().ordinal() < site.getPhase().ordinal()
                        || (ack.phase() == Phase.COMPLETED && job.getStatus() != Status.COMMITTING)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Participant reported an inconsistent phase");
                }
                site.acknowledge(ack.phase(), ack.detail());
            } catch (RestClientException | ResponseStatusException ex) {
                verified = false;
                site.acknowledge(site.getPhase(), diagnostic(ex, "Site is unreachable"));
            }
        }
        return verified;
    }

    private void deliver(TablePurgeJob job, boolean prepare) {
        String phase = prepare ? "prepare" : "commit";
        String suffix = "/table/{table}/purge-" + phase + "?operationId={op}";
        call(replication, "Replication Service", "/api/replication/database/{db}" + suffix, job);
        call(data, "Data Service", "/api/v1/database/{db}" + suffix, job);
    }

    private static String diagnostic(RuntimeException ex, String fallback) {
        if (ex instanceof RestClientResponseException response) {
            return "Peer returned HTTP " + response.getStatusCode().value();
        }
        if (ex instanceof ResponseStatusException status && status.getReason() != null) {
            return status.getReason();
        }
        return fallback;
    }

    private void call(RestTemplate client, String service, String path, TablePurgeJob job) {
        try {
            var response = client.exchange(path, HttpMethod.POST, HttpEntity.EMPTY, Void.class,
                    job.getDatabaseId(), job.getTableId(), job.getOperationId());
            if (response.getStatusCode() != HttpStatus.NO_CONTENT) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, service + " returned an incomplete acknowledgement");
            }
        } catch (RestClientResponseException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    service + " returned HTTP " + ex.getStatusCode().value() + " during " + job.getStatus(), ex);
        } catch (RestClientException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Awaiting a response from " + service, ex);
        }
    }
}
