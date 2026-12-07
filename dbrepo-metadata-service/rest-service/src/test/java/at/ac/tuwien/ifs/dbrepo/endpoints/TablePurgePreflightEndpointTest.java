package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.service.TablePurgePreflightService;
import at.ac.tuwien.ifs.dbrepo.service.TablePurgeService;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite;
import java.util.List;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitConfig(TablePurgePreflightEndpointTest.Config.class)
class TablePurgePreflightEndpointTest {
    @Autowired TablePurgePreflightEndpoint endpoint;
    @Autowired TablePurgePreflightService service;
    @Autowired TablePurgeService jobs;
    private final UUID db = UUID.randomUUID(), table = UUID.randomUUID();

    @TestConfiguration
    @EnableMethodSecurity
    static class Config {
        @Bean EntityManagerFactory entityManagerFactory() { return mock(EntityManagerFactory.class); }
        @Bean TablePurgePreflightService preflight() { return mock(TablePurgePreflightService.class); }
        @Bean TablePurgeService jobs() { return mock(TablePurgeService.class); }
        @Bean TablePurgePreflightEndpoint endpoint(TablePurgePreflightService service, TablePurgeService jobs) {
            return new TablePurgePreflightEndpoint(service, jobs);
        }
    }

    @BeforeEach
    void clearMock() { reset(service, jobs); }

    @Test
    @WithAnonymousUser
    void anonymousCannotInspect() {
        assertThrows(AccessDeniedException.class, () -> endpoint.inspect(db, table));
        assertThrows(AccessDeniedException.class, () -> endpoint.inspectCoordinated(db, table));
        verifyNoInteractions(service, jobs);
    }

    @Test
    @WithMockUser(authorities = {"delete-table", "escalated-table-handling", "replication"})
    void ownerAndReplicationAuthoritiesCannotInspect() {
        assertThrows(AccessDeniedException.class, () -> endpoint.inspect(db, table));
        assertThrows(AccessDeniedException.class, () -> endpoint.inspectCoordinated(db, table));
        verifyNoInteractions(service, jobs);
    }

    @Test
    @WithMockUser(authorities = "system")
    void systemCanGetThePreflightReport() throws Exception {
        MockMvcBuilders.standaloneSetup(endpoint).build().perform(get(
                "/api/v1/database/{db}/table/{table}/purge/preflight", db, table)).andExpect(status().isOk());
        verify(service).inspect(db, table);
    }

    @Test
    @WithMockUser(authorities = "system")
    void coordinatedModeUsesThePersistedRoster() throws Exception {
        final var roster = List.of(new PurgeSite("https://a.example", db, table),
                new PurgeSite("https://b.example", UUID.randomUUID(), UUID.randomUUID()));
        final var job = mock(TablePurgeJob.class);
        when(jobs.status(db, table)).thenReturn(job);
        when(job.getCoordinatorSite()).thenReturn("https://a.example");
        when(job.getSites()).thenReturn(roster);
        MockMvcBuilders.standaloneSetup(endpoint).build().perform(get(
                "/api/v1/database/{db}/table/{table}/purge/preflight", db, table).param("coordinated", "true"))
                .andExpect(status().isOk());
        verify(service).inspectCoordinated(db, table, roster);
        verifyNoMoreInteractions(service);
    }
}
