package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.service.TablePurgePreflightService;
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
    private final UUID db = UUID.randomUUID(), table = UUID.randomUUID();

    @TestConfiguration
    @EnableMethodSecurity
    static class Config {
        @Bean EntityManagerFactory entityManagerFactory() { return mock(EntityManagerFactory.class); }
        @Bean TablePurgePreflightService preflight() { return mock(TablePurgePreflightService.class); }
        @Bean TablePurgePreflightEndpoint endpoint(TablePurgePreflightService service) {
            return new TablePurgePreflightEndpoint(service);
        }
    }

    @BeforeEach
    void clearMock() { reset(service); }

    @Test
    @WithAnonymousUser
    void anonymousCannotInspect() {
        assertThrows(AccessDeniedException.class, () -> endpoint.inspect(db, table));
        verifyNoInteractions(service);
    }

    @Test
    @WithMockUser(authorities = {"delete-table", "escalated-table-handling", "replication"})
    void ownerAndReplicationAuthoritiesCannotInspect() {
        assertThrows(AccessDeniedException.class, () -> endpoint.inspect(db, table));
        verifyNoInteractions(service);
    }

    @Test
    @WithMockUser(authorities = "system")
    void systemCanGetThePreflightReport() throws Exception {
        MockMvcBuilders.standaloneSetup(endpoint).build().perform(get(
                "/api/v1/database/{db}/table/{table}/purge/preflight", db, table)).andExpect(status().isOk());
        verify(service).inspect(db, table);
    }
}
