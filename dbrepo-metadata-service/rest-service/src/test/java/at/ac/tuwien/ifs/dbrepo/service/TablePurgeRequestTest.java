package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.test.BaseTest;
import at.ac.tuwien.ifs.dbrepo.endpoints.TablePurgeEndpoint;
import at.ac.tuwien.ifs.dbrepo.metadata.*;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob.Status;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@Transactional
class TablePurgeRequestTest extends BaseTest {
    @Autowired TablePurgeService service;
    @Autowired TablePurgeJobRepository jobs;
    @Autowired DatabaseRepository databases;
    @Autowired TableRepository tables;
    @Autowired LicenseRepository licenses;
    @Autowired ContainerRepository containers;
    @Autowired EntityManager entityManager;

    @BeforeEach void fixture() {
        licenses.save(LICENSE_1);
        containers.save(CONTAINER_1);
        databases.saveAndFlush(DATABASE_1);
    }

    @Test void scopeAndArchiveAreRequired() {
        assertThrows(TableNotFoundException.class, () -> service.request(DATABASE_2_ID, TABLE_1_ID, "system", "case"));
        assertThrows(ResponseStatusException.class, () -> service.request(DATABASE_1_ID, TABLE_1_ID, "system", "case"));
        assertFalse(jobs.existsById(TABLE_1_ID));
    }

    @Test void whitespaceReasonIsRejectedByPublicEndpoint() throws Exception {
        MockMvcBuilders.standaloneSetup(new TablePurgeEndpoint(service)).build()
                .perform(post("/api/v1/database/{db}/table/{t}/purge", DATABASE_1_ID, TABLE_1_ID)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest());
        assertFalse(jobs.existsById(TABLE_1_ID));
    }

    @Test void replayRetainsOriginalApprovalAndPersistsTheAuthorizedInventory() throws Exception {
        final var table = tables.lockForPurge(TABLE_1_ID).orElseThrow();
        table.setArchivedAt(Instant.now());
        final var first = service.request(DATABASE_1_ID, TABLE_1_ID, "system-a", "  case 17  ");
        assertEquals(Status.QUEUED, first.getStatus());
        final UUID operation = first.getOperationId();
        final UUID subset = UUID.randomUUID(), pid = UUID.randomUUID();
        first.authorize(42L, Set.of(subset), Set.of(pid));
        jobs.flush();
        entityManager.clear();

        final var duplicate = service.request(DATABASE_1_ID, TABLE_1_ID, "system-b", "case 17");
        assertEquals(operation, duplicate.getOperationId());
        assertEquals("system-a", duplicate.getRequestedBy());
        assertEquals("case 17", duplicate.getReason());
        assertEquals(Set.of(pid), duplicate.getAffectedIdentifiers());
        final var approval = service.authorization(DATABASE_1_ID, TABLE_1_ID);
        assertTrue(approval.committed());
        assertEquals(42L, approval.physicalId());
        assertEquals(operation, approval.operationId());
        assertEquals(Set.of(subset), approval.affectedSubsets());

        duplicate.complete(Instant.now());
        assertFalse(service.authorization(DATABASE_1_ID, TABLE_1_ID).committed());
        assertEquals(Status.COMPLETED, service.request(DATABASE_1_ID, TABLE_1_ID, "system-b", "case 17").getStatus());
    }
}
