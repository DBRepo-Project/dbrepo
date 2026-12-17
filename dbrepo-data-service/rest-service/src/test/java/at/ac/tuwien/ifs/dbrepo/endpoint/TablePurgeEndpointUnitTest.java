package at.ac.tuwien.ifs.dbrepo.endpoint;

import at.ac.tuwien.ifs.dbrepo.endpoints.TablePurgeEndpoint;
import at.ac.tuwien.ifs.dbrepo.gateway.MetadataServiceGateway;
import at.ac.tuwien.ifs.dbrepo.service.impl.TablePurgeService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class TablePurgeEndpointUnitTest {
    @Configuration
    @EnableMethodSecurity
    static class Config {
        @Bean MetadataServiceGateway metadata() { return mock(MetadataServiceGateway.class); }
        @Bean TablePurgeService purge() { return mock(TablePurgeService.class); }
        @Bean TablePurgeEndpoint endpoint(MetadataServiceGateway metadata, TablePurgeService purge) {
            return new TablePurgeEndpoint(metadata, purge);
        }
    }

    @Test
    void inventoryAndExecutionRequireSystemAuthority() throws Exception {
        try (var app = new AnnotationConfigApplicationContext(Config.class)) {
            var endpoint = app.getBean(TablePurgeEndpoint.class);
            var service = app.getBean(TablePurgeService.class);
            UUID db = UUID.randomUUID(), table = UUID.randomUUID(), operation = UUID.randomUUID();
            for (String authority : List.of("delete-table", "delete-foreign-table", "replication")) {
                authenticate(authority);
                assertThrows(AccessDeniedException.class, () -> endpoint.blockers(db, table, true));
                assertThrows(AccessDeniedException.class, () -> endpoint.subsets(db, table, true));
                assertThrows(AccessDeniedException.class, () -> endpoint.prepare(db, table, operation));
                assertThrows(AccessDeniedException.class, () -> endpoint.commit(db, table, operation));
                assertThrows(AccessDeniedException.class, () -> endpoint.bootstrap(db, table, operation, "sample"));
                assertThrows(AccessDeniedException.class, () -> endpoint.execute(db, table, operation));
            }
            verifyNoInteractions(service);
            authenticate("system");
            endpoint.execute(db, table, operation);
            verify(service).purge(null, null, operation);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static void authenticate(String authority) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "test-user", "", List.of(new SimpleGrantedAuthority(authority))));
    }
}
