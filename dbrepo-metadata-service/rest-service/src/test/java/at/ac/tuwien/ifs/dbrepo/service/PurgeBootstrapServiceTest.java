package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.api.replication.DatabaseBootstrapDto.Tombstone;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.PurgeBootstrapReceiptDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.container.Container;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.*;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.metadata.*;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PurgeBootstrapServiceTest {
    final String source = "https://primary.example", dest = "https://replica.example";
    final UUID sourceDb = UUID.randomUUID(), targetDb = UUID.randomUUID(), subset = UUID.randomUUID();
    final Tombstone table = new Tombstone(UUID.randomUUID(), sourceDb, UUID.randomUUID(), "gone");
    final ReplicaTopologyGuard topology = mock(ReplicaTopologyGuard.class);
    final DatabaseRepository databases = mock(DatabaseRepository.class);
    final TableRepository tables = mock(TableRepository.class);
    final TablePurgeJobRepository jobs = mock(TablePurgeJobRepository.class);
    final RestTemplate peer = mock(RestTemplate.class), data = mock(RestTemplate.class);
    final ReplicationPeers peers = new ReplicationPeers(source + "," + dest);
    final PurgeBootstrapService receiver = new PurgeBootstrapService(topology, databases, tables, jobs, peers, peer, data, dest);
    final Database local = new Database();

    @BeforeEach void setUp() {
        local.setId(targetDb);
        local.setCreationLocation(source);
        local.getReplicaUrls().add(ReplicaLocation.builder().url(source).replicaDatabaseId(sourceDb).build());
        when(databases.findById(targetDb)).thenReturn(Optional.of(local));
    }

    private void attest(UUID target) {
        var proof = new PurgeBootstrapService.Proof(table, "operator", "approved removal", Set.of(subset));
        when(peer.getForEntity(startsWith(source), eq(PurgeBootstrapService.Manifest.class), eq(sourceDb), eq(dest), eq(targetDb)))
                .thenReturn(ResponseEntity.ok(new PurgeBootstrapService.Manifest(1, source, sourceDb, dest, target, List.of(proof))));
    }

    @Test void installsOnlyBoundCompletedManifestAndConfirmsDurablePhysicalReceipt() {
        attest(targetDb);
        var storage = receiver.fresh(local, sourceDb);
        assertEquals(table.operationId(), storage.getFirst().operationId());
        assertEquals(Set.of(subset), storage.getFirst().affectedSubsets());
        var capture = ArgumentCaptor.forClass(TablePurgeJob.class);
        verify(jobs).save(capture.capture());
        var job = capture.getValue();
        assertEquals("operator", job.getRequestedBy());
        assertEquals(Set.of(subset), job.getAffectedSubsets());
        assertEquals(TablePurgeJob.Status.COMPLETED, job.getStatus());
        when(jobs.findByDatabaseIdAndOriginDatabaseIdAndOriginTableId(targetDb, sourceDb, table.sourceTableId()))
                .thenReturn(Optional.of(job));
        when(data.postForEntity(contains("purge-bootstrap"), isNull(), eq(Void.class), eq(targetDb),
                eq(table.sourceTableId()), eq(table.operationId()), eq("gone"))).thenReturn(ResponseEntity.noContent().build());
        var receipt = new PurgeBootstrapReceiptDto(table.operationId(), sourceDb, table.sourceTableId(), dest, targetDb);
        assertEquals(receipt, receiver.confirm(targetDb, table.sourceTableId(), table));
        assertEquals(receipt, receiver.confirm(targetDb, table.sourceTableId(), table));
        assertEquals(receipt, receiver.receipt(targetDb, sourceDb, table.sourceTableId()));
        verify(jobs, times(1)).save(any());
    }

    @Test void rejectsSpoofedDestinationOriginTableAndPriorMaterializationBeforeInstallation() {
        attest(UUID.randomUUID());
        assertThrows(ResponseStatusException.class, () -> receiver.fresh(local, sourceDb));
        attest(targetDb);
        assertThrows(ResponseStatusException.class, () -> receiver.confirm(targetDb, table.sourceTableId(),
                new Tombstone(UUID.randomUUID(), sourceDb, table.sourceTableId(), table.internalName())));
        when(tables.existsById(table.sourceTableId())).thenReturn(true, false);
        assertThrows(ResponseStatusException.class, () -> receiver.fresh(local, sourceDb));
        when(jobs.lockByTableId(table.sourceTableId())).thenReturn(Optional.of(
                new TablePurgeJob(UUID.randomUUID(), table.sourceTableId(), "operator", "different")));
        assertThrows(ResponseStatusException.class, () -> receiver.fresh(local, sourceDb));
        local.setCreationLocation("https://untrusted.example");
        assertThrows(IllegalArgumentException.class, () -> receiver.fresh(local, sourceDb));
        verify(jobs, never()).save(any());
        verifyNoInteractions(data);
    }

    @Test void partialLegacyCreationRequiresSiteBindingBeforeReceivingTombstones() {
        var primary = new PurgeBootstrapService(topology, databases, tables, jobs, peers, peer, data, source);
        var db = new Database();
        db.setId(sourceDb);
        UUID container = UUID.randomUUID();
        db.setContainer(Container.builder().id(container).build());
        var route = ReplicaLocation.builder().url(dest).build();
        db.getReplicaUrls().add(route);
        when(topology.lock(sourceDb)).thenReturn(db);

        UUID legacy = ReplicationCreation.localId("DATABASE", container, source, sourceDb);
        var empty = primary.manifest(sourceDb, dest, legacy);
        assertEquals(legacy, empty.targetDatabaseId());
        assertEquals(dest, empty.targetSite());
        assertTrue(empty.purges().isEmpty());

        var archived = new at.ac.tuwien.ifs.dbrepo.core.entity.database.table.Table();
        archived.setId(table.sourceTableId());
        archived.setInternalName("withdrawn");
        archived.setArchivedAt(java.time.Instant.now());
        db.getTables().add(archived);
        var job = new TablePurgeJob(sourceDb, archived.getId(), "operator", "approved removal");
        job.authorize(17, Set.of(), Set.of());
        job.complete(java.time.Instant.now());
        when(jobs.findByDatabaseIdAndStatusOrderByTableId(sourceDb, TablePurgeJob.Status.COMPLETED)).thenReturn(List.of(job));

        var refusal = assertThrows(ResponseStatusException.class, () -> primary.manifest(sourceDb, dest, legacy));
        assertEquals(409, refusal.getStatusCode().value());
        UUID scoped = ReplicationCreation.localId("DATABASE", container, source, sourceDb, dest);
        assertEquals(job.getOperationId(), primary.manifest(sourceDb, dest, scoped).purges().getFirst().table().operationId());
        route.setReplicaDatabaseId(legacy);
        assertEquals(job.getOperationId(), primary.manifest(sourceDb, dest, legacy).purges().getFirst().table().operationId());
    }

    @Test void primaryRequiresRegisteredDestinationAndExactDatabaseIdentityBeforeAndAfterMapping() {
        var primary = new PurgeBootstrapService(topology, databases, tables, jobs, peers, peer, data, source);
        var db = new Database();
        db.setId(sourceDb);
        db.setContainer(Container.builder().id(UUID.randomUUID()).build());
        var route = ReplicaLocation.builder().url(dest).build();
        when(topology.lock(sourceDb)).thenReturn(db);
        assertThrows(ResponseStatusException.class, () -> primary.manifest(sourceDb, dest, targetDb));
        db.getReplicaUrls().add(route);
        assertThrows(ResponseStatusException.class, () -> primary.manifest(sourceDb, dest, targetDb));
        var deterministic = ReplicationCreation.localId("DATABASE", db.getContainer().getId(), source, sourceDb, dest);
        assertEquals(deterministic, primary.manifest(sourceDb, dest, deterministic).targetDatabaseId());
        route.setReplicaDatabaseId(targetDb);
        assertThrows(ResponseStatusException.class, () -> primary.manifest(sourceDb, dest, deterministic));
        assertEquals(targetDb, primary.manifest(sourceDb, dest, targetDb).targetDatabaseId());
    }
}
