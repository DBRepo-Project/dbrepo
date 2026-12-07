package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.service.DistributedPurgePeers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class DistributedPurgePeerAuthorizationTest {
    @TestConfiguration
    @EnableMethodSecurity
    static class Config {
        @Bean DistributedPurgePeers peers() { return mock(DistributedPurgePeers.class); }
        @Bean DistributedPurgePeerEndpoint endpoint(DistributedPurgePeers peers) {
            return new DistributedPurgePeerEndpoint(peers);
        }
    }

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test
    void bothPeerRoutesRequireReplicationAuthority() {
        UUID db = UUID.randomUUID(), table = UUID.randomUUID(), operation = UUID.randomUUID();
        try (var context = new AnnotationConfigApplicationContext(Config.class)) {
            var endpoint = context.getBean(DistributedPurgePeerEndpoint.class);
            var service = context.getBean(DistributedPurgePeers.class);
            authenticate("delete-foreign-table");
            assertThrows(AccessDeniedException.class, () -> endpoint.manifest(db, table, operation));
            assertThrows(AccessDeniedException.class, () -> endpoint.enroll(db, table, operation));
            verifyNoInteractions(service);
            authenticate("replication");
            endpoint.manifest(db, table, operation);
            endpoint.enroll(db, table, operation);
            verify(service).manifest(db, table, operation);
            verify(service).enroll(db, table, operation);
        }
    }

    private void authenticate(String authority) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "test-account", null, List.of(new SimpleGrantedAuthority(authority))));
    }
}
