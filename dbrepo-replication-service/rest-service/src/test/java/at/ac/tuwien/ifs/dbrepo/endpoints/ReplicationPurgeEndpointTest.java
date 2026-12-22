package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.service.ReplicationService;
import at.ac.tuwien.ifs.dbrepo.service.outbox.FileReplicationOutboxService;
import at.ac.tuwien.ifs.dbrepo.service.transport.ReplicationAmqp;
import at.ac.tuwien.ifs.dbrepo.service.transport.ReplicationTransportRoutes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReplicationPurgeEndpointTest {
    @TempDir Path temp;

    @Test
    void localAuthorityAndBrokerEvidenceGateDurableAcknowledgement() throws Exception {
        UUID database = UUID.randomUUID(), table = UUID.randomUUID(), operation = UUID.randomUUID();
        var mapper = new ObjectMapper();
        var metadata = mock(RestTemplate.class);
        var amqp = mock(ReplicationAmqp.class);
        var routes = new ReplicationTransportRoutes(mapper, temp.resolve("routes"));
        var replication = mock(ReplicationService.class);
        doAnswer(request -> { request.<Runnable>getArgument(0).run(); return null; })
                .when(replication).withDeliveryBarrier(any());
        String auth = "/api/v1/database/{db}/table/{table}/purge-authorization";
        try (var outbox = new FileReplicationOutboxService(mapper, temp.resolve("outbox").toString())) {
            var endpoint = new ReplicationPurgeEndpoint(new PurgeInventoryEndpoint(routes, outbox,
                    "https://peer.example", "https://local.example"), replication, outbox, routes, amqp, metadata);
            assertEquals("hasAuthority('system')", ReplicationPurgeEndpoint.class.getAnnotation(PreAuthorize.class).value());
            when(metadata.getForObject(auth, ReplicationPurgeEndpoint.Authorization.class, database, table))
                    .thenReturn(new ReplicationPurgeEndpoint.Authorization(UUID.randomUUID(), true, false, Set.of(), "archived"));
            assertEquals(403, assertThrows(ResponseStatusException.class,
                    () -> endpoint.prepare(database, table, operation)).getStatusCode().value());
            when(metadata.getForObject(auth, ReplicationPurgeEndpoint.Authorization.class, database, table))
                    .thenReturn(new ReplicationPurgeEndpoint.Authorization(operation, true, false, Set.of(), "archived"));
            when(amqp.hasBrokerQueues()).thenReturn(true);
            assertTrue(endpoint.inspect(database, table).blockers().contains("rabbitmq_pending_delivery_unproven"));
            assertEquals(409, assertThrows(ResponseStatusException.class,
                    () -> endpoint.prepare(database, table, operation)).getStatusCode().value());
            assertTrue(outbox.purgeFences().isEmpty());
            when(amqp.hasBrokerQueues()).thenReturn(false);
            endpoint.prepare(database, table, operation);
            assertEquals("PREPARED", endpoint.inspect(database, table).phase());
            assertEquals(403, assertThrows(ResponseStatusException.class,
                    () -> endpoint.commit(database, table, operation)).getStatusCode().value());
            when(metadata.getForObject(auth, ReplicationPurgeEndpoint.Authorization.class, database, table))
                    .thenReturn(new ReplicationPurgeEndpoint.Authorization(operation, true, true, Set.of(), "archived"));
            endpoint.commit(database, table, operation);
            endpoint.commit(database, table, operation);
            assertEquals(operation, endpoint.inspect(database, table).operationId());
            assertEquals("COMMITTED", endpoint.inspect(database, table).phase());
        }
    }

    @Test
    void switchingTransportCannotRemoveBrokerHistory() throws Exception {
        UUID database = UUID.randomUUID();
        var path = temp.resolve("routes");
        var mapper = new ObjectMapper();
        var routes = new ReplicationTransportRoutes(mapper, path);
        routes.save(database, "https://peer.example", ReplicationTransportRoutes.Transport.RABBITMQ, null);
        routes.save(database, "https://peer.example", ReplicationTransportRoutes.Transport.REST, null);
        assertTrue(new ReplicationTransportRoutes(mapper, path).findAll().getFirst().rabbitHistory());
    }
}
