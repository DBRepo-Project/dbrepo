package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.api.replication.DatabaseBootstrapDto.Tombstone;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.PurgeBootstrapReceiptDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.PurgeBootstrapStorageDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicationCreation;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationSites;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TablePurgeJobRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TableRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob.Status;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

@Service
public class PurgeBootstrapService {
    public record Proof(Tombstone table, String requestedBy, String reason, Set<UUID> affectedSubsets) {}
    public record Manifest(int version, String sourceSite, UUID sourceDatabaseId, String targetSite,
                           UUID targetDatabaseId, List<Proof> purges) {}

    private final ReplicaTopologyGuard topology;
    private final DatabaseRepository databases;
    private final TableRepository tables;
    private final TablePurgeJobRepository jobs;
    private final ReplicationPeers peers;
    private final RestTemplate peer;
    private final RestTemplate data;
    private final String localSite;

    public PurgeBootstrapService(ReplicaTopologyGuard topology, DatabaseRepository databases,
            TableRepository tables, TablePurgeJobRepository jobs, ReplicationPeers peers, @Qualifier("purgePeerRestTemplate") RestTemplate peer,
            @Qualifier("purgeDataRestTemplate") RestTemplate data, @Value("${dbrepo.baseUrl}") String localSite) {
        this.topology = topology;
        this.databases = databases;
        this.jobs = jobs;
        this.tables = tables;
        this.peers = peers;
        this.peer = peer;
        this.data = data;
        this.localSite = localSite;
    }

    /** Source attestation for a registered site and its exact database creation identity. */
    @Transactional
    public Manifest manifest(UUID db, String targetSite, UUID targetDatabase) {
        var database = topology.lock(db);
        String target = peers.requireAllowedSite(targetSite);
        require(!database.isReplicaPrivate() && database.getOriginOwnerSite() == null && database.getReplicationAccessStatus() == null
                && !ReplicationSites.isReplica(database.getCreationLocation(), localSite)
                && ReplicationSites.isReplica(target, localSite), "Invalid bootstrap origin or target");
        var mappings = database.getReplicaUrls().stream().filter(r -> target.equals(r.getUrl())).toList();
        require(mappings.size() == 1, "Target is not registered at this primary");
        UUID mapped = mappings.getFirst().getReplicaDatabaseId();
        var completed = jobs.findByDatabaseIdAndStatusOrderByTableId(db, Status.COMPLETED);
        if (mapped != null) {
            require(mapped.equals(targetDatabase), "Destination database mapping changed");
        } else {
            UUID container = database.getContainer().getId();
            UUID scoped = ReplicationCreation.localId("DATABASE", container, localSite, db, target);
            if (!scoped.equals(targetDatabase)) {
                UUID legacy = ReplicationCreation.localId("DATABASE", container, localSite, db);
                require(legacy.equals(targetDatabase), "Unverified destination database creation identity");
                require(completed.isEmpty(), "Legacy destination requires a verified site mapping before transferring purge receipts");
            }
        }
        var proofs = completed.stream()
                .map(job -> new Proof(ReplicaTopologyGuard.tombstone(database, job), job.getRequestedBy(),
                        job.getReason(), Set.copyOf(job.getAffectedSubsets()))).toList();
        return new Manifest(1, canonicalLocal(), db, target, targetDatabase, proofs);
    }

    /** Called within database creation. Data receipts and their acknowledgement precede metadata publication. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<PurgeBootstrapStorageDto> fresh(Database target, UUID sourceDatabase) {
        var manifest = fetch(target, sourceDatabase);
        var storage = new ArrayList<PurgeBootstrapStorageDto>();
        Set<UUID> seen = new HashSet<>();
        for (var proof : manifest.purges()) {
            var t = proof.table();
            require(seen.add(t.sourceTableId()), "Duplicate table in bootstrap manifest");
            require(!tables.existsById(t.sourceTableId()) && jobs.lockByTableId(t.sourceTableId()).isEmpty(),
                    "Purge table identity already exists at this site");
            jobs.save(TablePurgeJob.bootstrap(target.getId(), sourceDatabase, t.sourceTableId(), t.operationId(),
                    manifest.sourceSite(), t.internalName(), proof.requestedBy(), proof.reason(), proof.affectedSubsets()));
            storage.add(new PurgeBootstrapStorageDto(t.operationId(), sourceDatabase, t.sourceTableId(), target.getId(),
                    t.internalName(), proof.affectedSubsets()));
        }
        return storage;
    }

    private Manifest fetch(Database target, UUID sourceDatabase) {
        String origin = peers.requireAllowedSite(target.getCreationLocation());
        require(ReplicationSites.isReplica(origin, localSite), "Bootstrap requires a remote primary");
        var source = target.getReplicaUrls().stream().filter(r -> origin.equals(r.getUrl())).toList();
        require(source.size() == 1 && sourceDatabase.equals(source.getFirst().getReplicaDatabaseId()),
                "Unverified primary database mapping");
        var response = peer.getForEntity(origin + "/api/v1/database/{db}/purge-bootstrap"
                        + "?targetSite={target}&targetDatabaseId={targetDb}", Manifest.class,
                sourceDatabase, canonicalLocal(), target.getId());
        var m = response.getBody();
        require(response.getStatusCode() == HttpStatus.OK && m != null && m.version() == 1
                && origin.equals(m.sourceSite()) && sourceDatabase.equals(m.sourceDatabaseId())
                && canonicalLocal().equals(m.targetSite()) && target.getId().equals(m.targetDatabaseId())
                && m.purges() != null, "Bootstrap authority returned an unbound manifest");
        for (var p : m.purges()) {
            require(p != null && p.table() != null && p.table().operationId() != null && p.table().sourceTableId() != null
                    && sourceDatabase.equals(p.table().sourceDatabaseId()) && p.table().internalName() != null
                    && p.table().internalName().matches("[A-Za-z0-9_]{1,64}") && p.affectedSubsets() != null
                    && p.affectedSubsets().stream().allMatch(Objects::nonNull) && p.requestedBy() != null
                    && !p.requestedBy().isBlank() && p.reason() != null && !p.reason().isBlank(),
                    "Incomplete bootstrap tombstone");
        }
        return m;
    }

    @Transactional(readOnly = true)
    public PurgeBootstrapReceiptDto confirm(UUID targetDb, UUID table, Tombstone t) {
        require(table.equals(t.sourceTableId()), "Bootstrap request table mismatch");
        var target = databases.findById(targetDb).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var m = fetch(target, t.sourceDatabaseId());
        var proof = m.purges().stream().filter(p -> p.table().equals(t)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Primary has no matching completed purge"));
        var job = completed(targetDb, t.sourceDatabaseId(), table);
        require(m.sourceSite().equals(job.getCoordinatorSite()) && job.getPhysicalId() == null
                && job.getOperationId().equals(t.operationId()) && t.internalName().equals(job.getPhysicalName())
                && job.getRequestedBy().equals(proof.requestedBy()) && job.getReason().equals(proof.reason())
                && job.getAffectedSubsets().equals(proof.affectedSubsets()), "Conflicting local bootstrap receipt");
        var response = data.postForEntity("/api/v1/database/{db}/table/{table}/purge-bootstrap"
                        + "?operationId={op}&internalName={name}", null, Void.class,
                targetDb, table, t.operationId(), t.internalName());
        require(response.getStatusCode() == HttpStatus.NO_CONTENT, "Data Service did not confirm the tombstone");
        return receipt(targetDb, t.sourceDatabaseId(), table);
    }

    @Transactional(readOnly = true)
    public PurgeBootstrapReceiptDto receipt(UUID targetDb, UUID sourceDb, UUID sourceTable) {
        var job = completed(targetDb, sourceDb, sourceTable);
        return new PurgeBootstrapReceiptDto(job.getOperationId(), sourceDb, sourceTable, canonicalLocal(), targetDb);
    }

    private TablePurgeJob completed(UUID targetDb, UUID sourceDb, UUID sourceTable) {
        return jobs.findByDatabaseIdAndOriginDatabaseIdAndOriginTableId(targetDb, sourceDb, sourceTable)
                .filter(j -> j.getStatus() == Status.COMPLETED && j.getCompletedAt() != null)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Missing completed local purge receipt"));
    }

    private String canonicalLocal() {
        return new ReplicationPeers(localSite).requireAllowedSite(localSite);
    }

    private static void require(boolean valid, String reason) {
        if (!valid) throw new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }
}
