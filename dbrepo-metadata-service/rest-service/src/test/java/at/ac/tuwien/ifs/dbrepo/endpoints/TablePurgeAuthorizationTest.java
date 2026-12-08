package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.service.TablePurgeService;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.userdetails.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TablePurgeAuthorizationTest {
    @TestConfiguration
    @EnableMethodSecurity
    static class Config {
        @Bean TablePurgeService service() { return mock(TablePurgeService.class); }
        @Bean TablePurgeEndpoint endpoint(TablePurgeService service) { return new TablePurgeEndpoint(service); }
    }

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test
    void ownersAdministratorsAndReplicationAccountsCannotSubmitOrReadPurgeRequests() {
        final UUID db = UUID.randomUUID(), table = UUID.randomUUID();
        try (var context = new AnnotationConfigApplicationContext(Config.class)) {
            final var endpoint = context.getBean(TablePurgeEndpoint.class);
            for (String authority : List.of("delete-table", "delete-foreign-table", "replication")) {
                final var auth = new UsernamePasswordAuthenticationToken("owner", null,
                        List.of(new SimpleGrantedAuthority(authority)));
                SecurityContextHolder.getContext().setAuthentication(auth);
                assertThrows(AccessDeniedException.class, () -> endpoint.request(db, table,
                        new TablePurgeEndpoint.Request("A reason"), auth));
                assertThrows(AccessDeniedException.class, () -> endpoint.status(db, table));
                assertThrows(AccessDeniedException.class, () -> endpoint.authorize(db, table));
            }
            verifyNoInteractions(context.getBean(TablePurgeService.class));
        }
    }

    @Test
    void systemRequestReturnsAStatusLinkAndRecordsAuthenticatedActor() throws Exception {
        final UUID db = UUID.randomUUID(), table = UUID.randomUUID();
        try (var context = new AnnotationConfigApplicationContext(Config.class)) {
            final var endpoint = context.getBean(TablePurgeEndpoint.class);
            final var service = context.getBean(TablePurgeService.class);
            final var user = User.withUsername("operator").password("unused").authorities("system").build();
            final var auth = new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities());
            SecurityContextHolder.getContext().setAuthentication(auth);
            final var job = new TablePurgeJob(db, table, "operator", "Case 317");
            when(service.request(db, table, "operator", "Case 317")).thenReturn(job);

            final var response = endpoint.request(db, table, new TablePurgeEndpoint.Request("Case 317"), auth);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            assertEquals("/api/v1/database/" + db + "/table/" + table + "/purge",
                    response.getHeaders().getLocation().getPath());
            assertSame(job, response.getBody());
            verify(service).request(db, table, "operator", "Case 317");
        }
    }
}
