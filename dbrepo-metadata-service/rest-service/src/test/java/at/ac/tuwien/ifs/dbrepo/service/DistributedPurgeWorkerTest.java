package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite.Phase;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob.Status;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

class DistributedPurgeWorkerTest {
    private final PurgeSite source = site("https://a.example"), replica = site("https://b.example");
    private final TablePurgePreflightService preflight = mock(TablePurgePreflightService.class);
    private final DistributedPurgePeers peers = mock(DistributedPurgePeers.class);
    private final IdentifierService pids = mock(IdentifierService.class);
    private final RestTemplate data = new RestTemplate(), replication = new RestTemplate();
    private final MockRestServiceServer storage = MockRestServiceServer.bindTo(data).build();
    private final MockRestServiceServer deliveries = MockRestServiceServer.bindTo(replication).build();

    private static PurgeSite site(String url) {
        return new PurgeSite(url, UUID.randomUUID(), UUID.randomUUID());
    }

    private TablePurgeJob job(PurgeSite local) {
        var job = new TablePurgeJob(local.getSiteDatabaseId(), local.getSiteTableId(), "system", "Depositor request");
        job.coordinate(job.getOperationId(), source.getSite(), source.getSiteDatabaseId(), source.getSiteTableId(),
                "observations", List.of(source, replica));
        return job;
    }

    private DistributedPurgeWorker worker(PurgeSite local) {
        return new DistributedPurgeWorker(preflight, peers, data, replication, pids, local.getSite());
    }

    private void expect(TablePurgeJob job, String phase, HttpStatus result) {
        String suffix = job.getDatabaseId() + "/table/" + job.getTableId() + "/purge-" + phase
                + "?operationId=" + job.getOperationId();
        deliveries.expect(requestTo("/api/replication/database/" + suffix)).andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));
        storage.expect(requestTo("/api/v1/database/" + suffix)).andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(result));
    }

    private DistributedPurgePeers.Acknowledgement ack(Phase phase) {
        return new DistributedPurgePeers.Acknowledgement(null, null, phase, null);
    }

    @Test
    void retryCommitsExpandedInventoryBeforePreparingAgain() throws Exception {
        var job = job(replica);
        var worker = worker(replica);
        var report = mock(TablePurgePreflightService.Report.class);
        when(report.physicalId()).thenReturn(41L);
        when(preflight.inspectCoordinated(job.getDatabaseId(), job.getTableId(), job.getSites())).thenReturn(report);
        expect(job, "prepare", HttpStatus.CONFLICT);
        expect(job, "prepare", HttpStatus.NO_CONTENT);
        worker.advance(job);
        worker.advance(job);
        assertNotNull(job.getLastError());

        var subset = UUID.randomUUID();
        var citation = UUID.randomUUID();
        when(report.affectedSubsetIds()).thenReturn(List.of(subset));
        when(report.affectedIdentifierIds()).thenReturn(List.of(citation));
        when(report.physicalId()).thenReturn(42L, 41L);
        worker.advance(job);
        assertTrue(job.getAffectedSubsets().isEmpty());
        worker.advance(job);
        assertEquals(Status.FENCING, job.getStatus());
        assertTrue(job.getAffectedSubsets().contains(subset));
        assertTrue(job.getAffectedIdentifiers().contains(citation));
        worker.advance(job);
        assertEquals(Status.PREPARED, job.getStatus());
        deliveries.verify();
        storage.verify();
        verifyNoInteractions(pids);
    }

    @Test
    void missingReplicaStopsCommitAndCompletionRequiresEveryReceipt() throws Exception {
        var job = job(source);
        var worker = worker(source);
        var report = mock(TablePurgePreflightService.Report.class);
        when(report.physicalId()).thenReturn(7L);
        when(preflight.inspectCoordinated(job.getDatabaseId(), job.getTableId(), job.getSites())).thenReturn(report);
        when(peers.status(job, replica)).thenThrow(new ResourceAccessException("offline"))
                .thenThrow(new ResourceAccessException("offline"))
                .thenThrow(new ResourceAccessException("offline"))
                .thenReturn(ack(Phase.PREPARED), ack(Phase.PREPARED), ack(Phase.COMPLETED));
        expect(job, "prepare", HttpStatus.NO_CONTENT);
        expect(job, "commit", HttpStatus.NO_CONTENT);
        worker.advance(job);
        assertEquals(Status.FENCING, job.getStatus());
        worker.advance(job);
        assertEquals(Phase.PREPARED, source.getPhase());
        worker.advance(job);
        assertEquals(Status.PREPARED, job.getStatus());
        assertEquals(Phase.WAITING, replica.getPhase());
        assertNotNull(replica.getDetail());
        verifyNoInteractions(pids);
        worker.advance(job);
        assertEquals(Status.COMMITTING, job.getStatus());
        worker.advance(job);
        assertEquals(Status.COMMITTING, job.getStatus());
        assertEquals(Phase.COMPLETED, source.getPhase());
        worker.advance(job);
        assertEquals(Status.COMPLETED, job.getStatus());
        verify(pids, times(1)).markDataUnavailable(eq(job.getDatabaseId()), eq(job.getAffectedIdentifiers()), any());
        storage.verify();
        deliveries.verify();
    }

    @Test
    void participantWaitsForVerifiedDecisionAndRetriesAmbiguousStorageAck() throws Exception {
        var job = job(replica);
        var worker = worker(replica);
        job.advance(Status.PREPARED);
        replica.acknowledge(Phase.PREPARED, null);
        when(peers.committed(job)).thenReturn(false, true);
        expect(job, "commit", HttpStatus.BAD_GATEWAY);
        expect(job, "commit", HttpStatus.NO_CONTENT);
        worker.advance(job);
        assertEquals(Status.PREPARED, job.getStatus());
        worker.advance(job);
        assertEquals(Status.COMMITTING, job.getStatus());
        worker.advance(job);
        assertEquals(Phase.PREPARED, replica.getPhase());
        verifyNoInteractions(pids);
        worker.advance(job);
        assertEquals(Status.COMPLETED, job.getStatus());
        storage.verify();
        deliveries.verify();
    }

    @Test
    void previouslyPreparedSiteMustConfirmBeforeTheCommitDecision() throws Exception {
        var job = job(source);
        source.acknowledge(Phase.PREPARED, null);
        replica.acknowledge(Phase.PREPARED, null);
        job.advance(Status.PREPARED);
        when(peers.status(job, replica)).thenReturn(ack(Phase.WAITING));
        worker(source).advance(job);
        assertEquals(Status.PREPARED, job.getStatus());
        assertNotNull(replica.getDetail());
        verifyNoInteractions(pids);
    }

    @Test
    void legacyManagedGrantMustDisappearUnderTheFence() throws Exception {
        var job = job(replica);
        var worker = worker(replica);
        var report = mock(TablePurgePreflightService.Report.class);
        when(report.physicalId()).thenReturn(41L);
        when(report.blockers()).thenReturn(List.of("DATA_managed_replica_sql_grant"));
        when(preflight.inspectCoordinated(job.getDatabaseId(), job.getTableId(), job.getSites())).thenReturn(report);
        worker.advance(job);
        assertEquals(Status.FENCING, job.getStatus());

        expect(job, "prepare", HttpStatus.NO_CONTENT);
        worker.advance(job);
        assertEquals(Status.FENCING, job.getStatus());
        assertEquals(Phase.WAITING, replica.getPhase());
        assertEquals("DATA_managed_replica_sql_grant", job.getLastError());
        verifyNoInteractions(pids);
    }
}
