package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.service.outbox.ReplicationOutboxEntry;
import at.ac.tuwien.ifs.dbrepo.service.outbox.ReplicationOutboxOperationType;
import at.ac.tuwien.ifs.dbrepo.service.outbox.ReplicationOutboxService;
import at.ac.tuwien.ifs.dbrepo.service.outbox.ReplicationOutboxStatus;
import at.ac.tuwien.ifs.dbrepo.service.transport.ReplicationTransportRoutes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PurgeInventoryEndpointTest {
    private final UUID database = UUID.randomUUID();
    private final UUID table = UUID.randomUUID();
    private final ReplicationTransportRoutes routes = mock(ReplicationTransportRoutes.class);
    private final ReplicationOutboxService outbox = mock(ReplicationOutboxService.class);
    private final PurgeInventoryEndpoint endpoint = new PurgeInventoryEndpoint(routes, outbox,
            "https://peer.example/,https://LOCAL.example:443/", "https://local.example");

    @Test
    void includesPendingAndRetainedTerminalDeliveriesWithoutReturningTheirPayloads() throws Exception {
        var pending = delivery(database, null, ReplicationOutboxStatus.PENDING);
        var completed = delivery(database, table, ReplicationOutboxStatus.SUCCEEDED);
        var unattributed = delivery(null, null, ReplicationOutboxStatus.CANCELLED);
        var remote = delivery(UUID.randomUUID(), null, ReplicationOutboxStatus.FAILED);
        remote.setRemoteTableId(table);
        var unrelated = delivery(UUID.randomUUID(), UUID.randomUUID(), ReplicationOutboxStatus.SUCCEEDED);
        var route = new ReplicationTransportRoutes.Route(database, "https://peer.example",
                ReplicationTransportRoutes.Transport.RABBITMQ, null);
        when(outbox.findAll()).thenReturn(List.of(pending, completed, unattributed, remote, unrelated));
        when(routes.findAll()).thenReturn(List.of(route));

        var result = endpoint.inspect(database, table);
        assertEquals(1, result.version());
        assertEquals(database, result.databaseId());
        assertEquals(table, result.tableId());
        assertEquals(List.of("https://peer.example"), result.configuredPeerSites());
        assertEquals(List.of(route), result.routes());
        assertEquals(List.of(pending.getId(), completed.getId(), unattributed.getId(), remote.getId()),
                result.deliveries().stream().map(PurgeInventoryEndpoint.Delivery::id).toList());
        assertTrue(result.deliveries().stream().allMatch(PurgeInventoryEndpoint.Delivery::retainedPayload));
        assertFalse(new ObjectMapper().writeValueAsString(result).contains("tuple value"));
        assertEquals("hasAuthority('system')", PurgeInventoryEndpoint.class.getAnnotation(PreAuthorize.class).value());
    }

    @Test
    void unreadableOutboxCannotBecomeAnEmptyInventory() {
        when(outbox.findAll()).thenThrow(new IllegalStateException("missing outbox"));
        assertThrows(IllegalStateException.class, () -> endpoint.inspect(database, table));
    }

    private ReplicationOutboxEntry delivery(UUID databaseId, UUID tableId, ReplicationOutboxStatus status) {
        return ReplicationOutboxEntry.builder().id(UUID.randomUUID())
                .operationType(ReplicationOutboxOperationType.DATA_CREATE).status(status)
                .localDatabaseId(databaseId).localTableId(tableId).payloadJson("tuple value").build();
    }
}
