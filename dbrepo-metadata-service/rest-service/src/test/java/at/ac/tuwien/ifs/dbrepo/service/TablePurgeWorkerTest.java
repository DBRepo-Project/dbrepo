package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.metadata.TablePurgeJobRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

class TablePurgeWorkerTest {
    private final UUID db = UUID.randomUUID(), table = UUID.randomUUID(), pid = UUID.randomUUID();
    private final TablePurgeJob job = new TablePurgeJob(db, table, "system", "Depositor request 42");
    private final TablePurgeJobRepository jobs = mock(TablePurgeJobRepository.class);
    private final IdentifierService pids = mock(IdentifierService.class);
    private final TablePurgePreflightService preflight = mock(TablePurgePreflightService.class);
    private final RestTemplate rest = new RestTemplate();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(rest).build();
    private final TablePurgeWorker worker = new TablePurgeWorker(jobs, preflight, rest, pids, mock(DistributedPurgeWorker.class));

    @BeforeEach
    void loadJob() {
        when(jobs.lockByTableId(table)).thenReturn(Optional.of(job));
    }

    @Test
    void authorizedJobResumesAndTombstonesOnlyAfterStorageConfirmation() throws Exception {
        final var report = mock(TablePurgePreflightService.Report.class);
        when(report.physicalId()).thenReturn(42L);
        when(report.affectedIdentifierIds()).thenReturn(List.of(pid));
        when(preflight.inspect(db, table)).thenReturn(report);
        worker.advance(table);
        assertEquals(Status.AUTHORIZED, job.getStatus());
        verifyNoInteractions(pids);
        expectDelete(HttpStatus.NO_CONTENT);
        worker.advance(table);
        worker.advance(table);
        assertEquals(Status.COMPLETED, job.getStatus());
        verify(pids).markDataUnavailable(db, Set.of(pid), job.getCompletedAt());
        server.verify();
    }

    @Test
    void missingInventoryBlocksBeforeDispatch() throws Exception {
        final var report = mock(TablePurgePreflightService.Report.class);
        when(report.blockers()).thenReturn(List.of("REPLICATION_INVENTORY_UNAVAILABLE"));
        when(preflight.inspect(db, table)).thenReturn(report);
        worker.advance(table);
        assertEquals(Status.BLOCKED, job.getStatus());
        assertEquals("REPLICATION_INVENTORY_UNAVAILABLE", job.getLastError());
        assertNull(job.getNextAttemptAt());
        verifyNoInteractions(pids);
    }

    @Test
    void uncertainAcknowledgementPreservesAuthorizationAndSchedulesReplay() throws Exception {
        job.authorize(42L, Set.of(), Set.of());
        expectDelete(HttpStatus.BAD_GATEWAY);
        worker.advance(table);
        assertEquals(Status.AUTHORIZED, job.getStatus());
        assertTrue(job.getNextAttemptAt().isAfter(Instant.now()));
        assertNull(job.getCompletedAt());
        verifyNoInteractions(pids);
        server.verify();
    }

    @Test
    void storageConflictNeedsAnotherExplicitRequest() throws Exception {
        job.authorize(42L, Set.of(), Set.of());
        expectDelete(HttpStatus.CONFLICT);
        worker.advance(table);
        assertEquals(Status.BLOCKED, job.getStatus());
        assertNull(job.getCompletedAt());
        verifyNoInteractions(pids);
        server.verify();
    }

    @Test
    void retryCannotAuthorizeAReplacementGeneration() throws Exception {
        job.authorize(42L, Set.of(), Set.of());
        job.block("Precondition changed");
        job.queue();
        final var report = mock(TablePurgePreflightService.Report.class);
        when(report.physicalId()).thenReturn(43L);
        when(preflight.inspect(db, table)).thenReturn(report);
        worker.advance(table);
        assertEquals(Status.BLOCKED, job.getStatus());
        assertEquals(42L, job.getPhysicalId());
        verifyNoInteractions(pids);
    }

    private void expectDelete(HttpStatus response) {
        server.expect(requestTo("/api/v1/database/" + db + "/table/" + table + "/purge?operationId=" + job.getOperationId()))
                .andExpect(method(HttpMethod.DELETE)).andRespond(withStatus(response));
    }
}
