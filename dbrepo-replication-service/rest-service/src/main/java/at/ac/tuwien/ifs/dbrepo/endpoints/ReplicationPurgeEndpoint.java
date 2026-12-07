package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.service.ReplicationService;
import at.ac.tuwien.ifs.dbrepo.service.outbox.*;
import at.ac.tuwien.ifs.dbrepo.service.transport.*;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/replication/database/{databaseId}/table/{tableId}")
@PreAuthorize("hasAuthority('system')")
public class ReplicationPurgeEndpoint {
    public record Inventory(int version, UUID databaseId, UUID tableId, List<String> configuredPeerSites,
                            List<ReplicationTransportRoutes.Route> routes, List<PurgeInventoryEndpoint.Delivery> deliveries,
                            List<String> blockers, UUID operationId, String phase) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Authorization(@JsonProperty("operation_id") UUID operationId,
                                @JsonProperty("prepared_authorized") boolean preparedAuthorized,
                                boolean committed, @JsonProperty("affected_subsets") Set<UUID> affectedSubsets,
                                @JsonProperty("internal_name") String internalName) { }

    private final PurgeInventoryEndpoint inventory;
    private final ReplicationService replication;
    private final ReplicationOutboxService outbox;
    private final ReplicationTransportRoutes routes;
    private final ReplicationAmqp amqp;
    private final RestTemplate metadata;

    public ReplicationPurgeEndpoint(PurgeInventoryEndpoint inventory, ReplicationService replication,
                                    ReplicationOutboxService outbox, ReplicationTransportRoutes routes,
                                    ReplicationAmqp amqp, @Qualifier("metadataServiceRestTemplate") RestTemplate metadata) {
        this.inventory = inventory;
        this.replication = replication;
        this.outbox = outbox;
        this.routes = routes;
        this.amqp = amqp;
        this.metadata = metadata;
    }

    @GetMapping(value = "/purge-inventory", params = "coordinated=true")
    public Inventory inspect(@PathVariable UUID databaseId, @PathVariable UUID tableId) {
        var auth = metadata.getForObject("/api/v1/database/{db}/table/{table}/purge-authorization",
                Authorization.class, databaseId, tableId);
        return inspect(databaseId, tableId, auth == null ? null : auth.internalName());
    }

    private Inventory inspect(UUID databaseId, UUID tableId, String internalName) {
        var local = inventory.inspect(databaseId, tableId);
        var blockers = new ArrayList<>(outbox.purgeBlockers(databaseId, tableId, internalName));
        if (amqp.hasBrokerQueues() || routes.hasBrokerHistory() || local.routes().stream().anyMatch(r -> r.rabbitHistory()
                || r.transport() == ReplicationTransportRoutes.Transport.RABBITMQ))
            blockers.add("rabbitmq_pending_delivery_unproven");
        var fence = outbox.purgeFences().stream().filter(f -> f.databaseId().equals(databaseId) && f.tableId().equals(tableId))
                .findFirst().orElse(null);
        return new Inventory(2, databaseId, tableId, local.configuredPeerSites(), local.routes(), local.deliveries(),
                blockers, fence == null ? null : fence.operationId(), fence == null ? null : fence.committed() ? "COMMITTED" : "PREPARED");
    }

    @PostMapping("/purge-prepare")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void prepare(@PathVariable UUID databaseId, @PathVariable UUID tableId, @RequestParam UUID operationId) {
        transition(databaseId, tableId, operationId, false);
    }

    @PostMapping("/purge-commit")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void commit(@PathVariable UUID databaseId, @PathVariable UUID tableId, @RequestParam UUID operationId) {
        transition(databaseId, tableId, operationId, true);
    }

    private void transition(UUID database, UUID table, UUID operation, boolean commit) {
        var auth = metadata.getForObject("/api/v1/database/{db}/table/{table}/purge-authorization",
                Authorization.class, database, table);
        if (auth == null || !operation.equals(auth.operationId())
                || !(commit ? auth.committed() : auth.preparedAuthorized()
                || auth.committed() && outbox.isPurgeCommitted(database, table)) || auth.affectedSubsets() == null)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing local authorization for this purge phase");
        replication.withDeliveryBarrier(() -> {
            synchronized (routes) {
                var saved = outbox.purgeFences().stream().filter(f -> f.databaseId().equals(database) && f.tableId().equals(table))
                        .findFirst().orElse(null);
                if (saved != null && (!saved.operationId().equals(operation) || !saved.affectedSubsets().equals(auth.affectedSubsets())
                        || !java.util.Objects.equals(saved.internalName(), auth.internalName())))
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Conflicting saved replication purge identity");
                if (saved != null && (!commit || saved.committed())) return;
                if (saved == null && auth.committed()) throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Committed metadata has no prepared outbox receipt");
                var evidence = inspect(database, table, auth.internalName());
                if (!evidence.blockers().isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, String.join(", ", evidence.blockers()));
                try {
                    if (commit) outbox.commitPurge(database, table, operation);
                    else outbox.preparePurge(database, table, operation, auth.affectedSubsets(), auth.internalName());
                } catch (IllegalStateException conflict) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, conflict.getMessage(), conflict);
                }
            }
        });
    }
}
