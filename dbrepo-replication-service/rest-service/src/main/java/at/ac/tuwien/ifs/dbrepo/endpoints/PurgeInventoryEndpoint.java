package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationSites;
import at.ac.tuwien.ifs.dbrepo.service.outbox.ReplicationOutboxEntry;
import at.ac.tuwien.ifs.dbrepo.service.outbox.ReplicationOutboxOperationType;
import at.ac.tuwien.ifs.dbrepo.service.outbox.ReplicationOutboxService;
import at.ac.tuwien.ifs.dbrepo.service.outbox.ReplicationOutboxStatus;
import at.ac.tuwien.ifs.dbrepo.service.transport.ReplicationTransportRoutes;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/replication")
@PreAuthorize("hasAuthority('system')")
public class PurgeInventoryEndpoint {

    private final ReplicationTransportRoutes routes;
    private final ReplicationOutboxService outbox;
    private final List<String> configuredPeerSites;

    public PurgeInventoryEndpoint(ReplicationTransportRoutes routes, ReplicationOutboxService outbox,
                                  @Value("${dbrepo.replication.allowedSites:}") String allowedSites,
                                  @Value("${dbrepo.baseUrl}") String localSite) {
        this.routes = routes;
        this.outbox = outbox;
        ReplicationPeers peers = new ReplicationPeers(allowedSites);
        this.configuredPeerSites = Arrays.stream(allowedSites.split(","))
                .map(String::trim).filter(site -> !site.isEmpty()).map(peers::requireAllowedSite)
                .filter(site -> ReplicationSites.isReplica(site, localSite)).distinct().sorted().toList();
    }

    @GetMapping(value = "/database/{databaseId}/table/{tableId}/purge-inventory", params = "!coordinated")
    @Operation(summary = "Inspect site-local replication evidence for an archived-table purge",
            description = "Includes database-wide work, unattributed deliveries and retained terminal entries. "
                    + "A snapshot cannot certify peer erasure or exclude in-flight deliveries.")
    public Inventory inspect(@PathVariable UUID databaseId, @PathVariable UUID tableId) {
        var knownRoutes = routes.findAll().stream()
                .filter(route -> databaseId.equals(route.databaseId()) || databaseId.equals(route.remoteDatabaseId()))
                .toList();
        var deliveries = outbox.findAll().stream()
                .filter(entry -> entry.getLocalDatabaseId() == null || databaseId.equals(entry.getLocalDatabaseId())
                        || databaseId.equals(entry.getRemoteDatabaseId()) || databaseId.equals(entry.getSourceDatabaseId())
                        || tableId.equals(entry.getSourceTableId()) || tableId.equals(entry.getLocalTableId())
                        || tableId.equals(entry.getRemoteTableId()))
                .map(Delivery::from).toList();
        return new Inventory(1, databaseId, tableId, configuredPeerSites, knownRoutes, deliveries);
    }

    public record Inventory(int version, UUID databaseId, UUID tableId, List<String> configuredPeerSites,
                            List<ReplicationTransportRoutes.Route> routes, List<Delivery> deliveries) {}

    public record Delivery(UUID id, String targetSiteUrl, ReplicationOutboxOperationType operationType,
                           ReplicationOutboxStatus status, UUID localDatabaseId, UUID localTableId,
                           UUID remoteDatabaseId, UUID remoteTableId, boolean retainedPayload,
                           UUID sourceDatabaseId, UUID sourceTableId) {
        static Delivery from(ReplicationOutboxEntry entry) {
            return new Delivery(entry.getId(), entry.getTargetSiteUrl(), entry.getOperationType(), entry.getStatus(),
                    entry.getLocalDatabaseId(), entry.getLocalTableId(), entry.getRemoteDatabaseId(),
                    entry.getRemoteTableId(), entry.getPayloadJson() != null, entry.getSourceDatabaseId(), entry.getSourceTableId());
        }
    }
}
