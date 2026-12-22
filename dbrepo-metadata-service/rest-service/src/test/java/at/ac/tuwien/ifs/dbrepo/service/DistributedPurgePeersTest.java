package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicaLocation;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicaTableLocation;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.Table;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TablePurgeJobRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TableRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob.Status;
import at.ac.tuwien.ifs.dbrepo.service.DistributedPurgePeers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class DistributedPurgePeersTest {
    private final Member primary = new Member("https://primary.test", UUID.randomUUID(), UUID.randomUUID());
    private final Member replica = new Member("https://replica.test", UUID.randomUUID(), UUID.randomUUID());
    private final UUID operation = UUID.randomUUID();
    private final Assignment grant = new Assignment(operation, primary, List.of(primary, replica), "operator", "approved erasure");
    private final TablePurgeJobRepository jobs = mock(TablePurgeJobRepository.class);
    private final DatabaseRepository databases = mock(DatabaseRepository.class);
    private final TableRepository tables = mock(TableRepository.class);
    private final RestTemplate client = new RestTemplate();
    private final MockRestServiceServer http = MockRestServiceServer.bindTo(client).build();
    private final ObjectMapper json = new ObjectMapper();
    private final Database database = new Database();
    private final Table table = new Table();

    @BeforeEach
    void configureMapping() {
        database.setId(replica.databaseId());
        database.setCreationLocation(primary.site());
        database.getReplicaUrls().add(ReplicaLocation.builder().url(primary.site()).replicaDatabaseId(primary.databaseId()).build());
        table.setId(replica.tableId());
        table.setTdbid(replica.databaseId());
        table.setCreationLocation(primary.site());
        table.setArchivedAt(Instant.now());
        table.setInternalName("observations");
        table.getReplicaUrls().add(ReplicaTableLocation.builder().url(primary.site()).replicaTableId(primary.tableId()).build());
        when(databases.findForUpdateById(replica.databaseId())).thenReturn(Optional.of(database));
        when(tables.lockForPurge(replica.tableId())).thenReturn(Optional.of(table));
    }

    private DistributedPurgePeers service(Member local) {
        return new DistributedPurgePeers(jobs, databases, tables, client,
                new ReplicationPeers(primary.site() + "," + replica.site()), local.site());
    }

    private void answer(Member at, HttpMethod method, Object body) throws Exception {
        http.expect(requestTo(at.site() + "/api/v1/database/" + at.databaseId() + "/table/" + at.tableId()
                        + "/purge/peer/" + operation))
                .andExpect(method(method)).andRespond(withSuccess(json.writeValueAsString(body), MediaType.APPLICATION_JSON));
    }

    private TablePurgeJob enrolled(Member local, Status status) {
        final var job = new TablePurgeJob(local.databaseId(), local.tableId(), grant.requestedBy(), grant.reason());
        job.coordinate(operation, primary.site(), primary.databaseId(), primary.tableId(), "observations",
                grant.sites().stream().map(m -> new PurgeSite(m.site(), m.databaseId(), m.tableId())).toList());
        job.advance(status);
        return job;
    }

    @Test
    void enrollsFromPrimaryEvidenceAndReplaysDurableResultAfterLostResponse() throws Exception {
        answer(primary, HttpMethod.GET, new Manifest(grant, Status.FENCING));
        var peers = service(replica);
        var first = peers.enroll(replica.databaseId(), replica.tableId(), operation);
        assertEquals(new Acknowledgement(grant, replica, PurgeSite.Phase.WAITING, null), first);
        var capture = ArgumentCaptor.forClass(TablePurgeJob.class);
        verify(jobs).save(capture.capture());
        var job = capture.getValue();
        assertEquals(Status.INVENTORY, job.getStatus());
        assertEquals("observations", job.getPhysicalName());
        when(jobs.lockByTableId(replica.tableId())).thenReturn(Optional.of(job));
        job.advance(Status.PREPARED);
        assertEquals(PurgeSite.Phase.PREPARED, peers.enroll(replica.databaseId(), replica.tableId(), operation).phase());
        assertThrows(ResponseStatusException.class, () -> peers.enroll(replica.databaseId(), replica.tableId(), UUID.randomUUID()));
        verify(jobs, times(1)).save(any());
        http.verify();
    }

    @Test
    void rejectsPrimaryManifestContainingWrongTargetAndMissingReciprocalMapping() throws Exception {
        var elsewhere = new Member(replica.site(), replica.databaseId(), UUID.randomUUID());
        var wrong = new Assignment(operation, primary, List.of(primary, elsewhere), grant.requestedBy(), grant.reason());
        answer(primary, HttpMethod.GET, new Manifest(wrong, Status.INVENTORY));
        var peers = service(replica);
        assertThrows(ResponseStatusException.class, () -> peers.enroll(replica.databaseId(), replica.tableId(), operation));
        table.getReplicaUrls().clear();
        assertThrows(ResponseStatusException.class, () -> peers.enroll(replica.databaseId(), replica.tableId(), operation));
        verify(jobs, never()).save(any());
        http.verify();
    }

    @Test
    void staleCommitCannotRebuildAnAbsentParticipantAndAnActiveTableCannotEnroll() throws Exception {
        answer(primary, HttpMethod.GET, new Manifest(grant, Status.COMMITTING));
        var peers = service(replica);
        assertThrows(ResponseStatusException.class, () -> peers.enroll(replica.databaseId(), replica.tableId(), operation));
        table.setArchivedAt(null);
        assertThrows(ResponseStatusException.class, () -> peers.enroll(replica.databaseId(), replica.tableId(), operation));
        verify(jobs, never()).save(any());
        http.verify();
    }

    @Test
    void participantRequiresExactImmutableManifestAndDurableDecision() throws Exception {
        var amended = new Assignment(operation, primary, grant.sites(), grant.requestedBy(), "replaced reason");
        answer(primary, HttpMethod.GET, new Manifest(grant, Status.PREPARED));
        answer(primary, HttpMethod.GET, new Manifest(amended, Status.COMMITTING));
        answer(primary, HttpMethod.GET, new Manifest(grant, Status.COMMITTING));
        var peers = service(replica);
        var job = enrolled(replica, Status.PREPARED);
        assertFalse(peers.committed(job));
        assertThrows(ResponseStatusException.class, () -> peers.committed(job));
        assertTrue(peers.committed(job));
        http.verify();
    }

    @Test
    void primaryRequiresExactParticipantAndMatchingAssignmentInAcknowledgement() throws Exception {
        var other = new Member(replica.site(), UUID.randomUUID(), replica.tableId());
        var wrongOperation = new Assignment(UUID.randomUUID(), primary, grant.sites(), grant.requestedBy(), grant.reason());
        answer(replica, HttpMethod.POST, new Acknowledgement(grant, other, PurgeSite.Phase.PREPARED, null));
        answer(replica, HttpMethod.POST, new Acknowledgement(wrongOperation, replica, PurgeSite.Phase.PREPARED, null));
        answer(replica, HttpMethod.POST, new Acknowledgement(grant, replica, PurgeSite.Phase.COMPLETED, null));
        answer(replica, HttpMethod.POST, new Acknowledgement(grant, replica, PurgeSite.Phase.PREPARED, "ready"));
        var peers = service(primary);
        var job = enrolled(primary, Status.PREPARED);
        var target = job.getSites().getLast();
        for (int i = 0; i < 3; i++) assertThrows(ResponseStatusException.class, () -> peers.status(job, target));
        assertEquals("ready", peers.status(job, target).detail());
        http.verify();
    }

    @Test
    void readOnlyProofExistsOnlyOnTheBoundPrimary() {
        when(jobs.findByDatabaseIdAndTableId(primary.databaseId(), primary.tableId())).thenReturn(Optional.of(enrolled(primary, Status.PREPARED)));
        assertEquals(new Manifest(grant, Status.PREPARED), service(primary).manifest(primary.databaseId(), primary.tableId(), operation));
        assertThrows(ResponseStatusException.class, () -> service(replica).manifest(primary.databaseId(), primary.tableId(), operation));
        assertThrows(ResponseStatusException.class, () -> service(primary).manifest(primary.databaseId(), primary.tableId(), UUID.randomUUID()));
        verify(jobs, never()).save(any());
    }
}
