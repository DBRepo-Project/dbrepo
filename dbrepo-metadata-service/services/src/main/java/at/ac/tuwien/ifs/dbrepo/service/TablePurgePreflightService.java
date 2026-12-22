package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationSites;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

@Service
public class TablePurgePreflightService {
    public record ReplicationInventory(List<String> configuredPeerSites, int routes, int deliveries) {}

    /** A point-in-time inventory. Callers must acquire the execution fence and repeat all checks before erasure. */
    public record Report(TablePurgeMetadata.Snapshot metadata, List<UUID> affectedSubsetIds, List<UUID> candidateSubsetIds,
                         List<UUID> affectedIdentifierIds, List<UUID> candidateIdentifierIds,
                         ReplicationInventory replicationInventory, Long physicalId, List<String> blockers) {
        public String tableName() { return metadata.tableName(); }
        public Instant archivedAt() { return metadata.archivedAt(); }
        public List<UUID> tableIdentifierIds() { return metadata.tableIdentifierIds(); }
        public List<UUID> candidateViewIds() { return metadata.candidateViewIds(); }
    }

    private final TablePurgeMetadata metadata;
    private final RestTemplate data;
    private final RestTemplate replication;
    private final List<String> configuredMetadataSites;

    public TablePurgePreflightService(TablePurgeMetadata metadata, @Qualifier("purgeDataRestTemplate") RestTemplate data,
                                      @Qualifier("purgeReplicationRestTemplate") RestTemplate replication,
                                      @Value("${dbrepo.replication.allowedSites:}") String allowedSites) {
        this.metadata = metadata;
        this.data = data;
        this.replication = replication;
        this.configuredMetadataSites = Arrays.stream(allowedSites.split(",")).map(String::trim)
                .filter(site -> !site.isEmpty()).toList();
    }

    public Report inspect(UUID databaseId, UUID tableId) throws TableNotFoundException {
        return inspect(databaseId, tableId, null);
    }

    /** The first roster entry identifies the primary. Each site verifies its own mappings before it acknowledges. */
    public Report inspectCoordinated(UUID databaseId, UUID tableId, List<PurgeSite> roster) throws TableNotFoundException {
        return inspect(databaseId, tableId, roster == null ? List.of() : new ArrayList<>(roster));
    }

    private Report inspect(UUID databaseId, UUID tableId, List<PurgeSite> roster) throws TableNotFoundException {
        final var local = metadata.inspect(databaseId, tableId);
        final var blockers = new ArrayList<String>();
        final boolean coordinated = roster != null;
        final String mode = coordinated ? "?coordinated=true" : "";
        final Map<String, PurgeSite> sites = new HashMap<>();
        if (local.archivedAt() == null) blockers.add("TABLE_ACTIVE");
        if (!coordinated && local.replica()) blockers.add("REPLICA");
        if (local.localSite() == null || local.localSite().isBlank()
                || ReplicationSites.isReplica(local.localSite(), local.localSite())) blockers.add("LOCAL_SITE_UNKNOWN");
        if (coordinated) {
            try {
                for (PurgeSite site : roster) {
                    if (site == null || site.getSiteDatabaseId() == null || site.getSiteTableId() == null
                            || sites.put(canonical(site.getSite()), site) != null) {
                        throw new IllegalArgumentException("Invalid roster mapping");
                    }
                }
                checkMappings(local, roster, sites);
                blockers.addAll(metadata.coordinatedHistoryBlockers(local, sites));
            } catch (IllegalArgumentException ex) {
                blockers.add("ROSTER_MAPPINGS_UNVERIFIED");
            }
        } else {
            addLocalReplicationBlockers(local, blockers);
        }
        if (!local.incomingForeignKeyIds().isEmpty()) blockers.add("REFERENCING_FOREIGN_KEYS");
        if (!local.candidateViewIds().isEmpty()) blockers.add("VIEW_DEPENDENCIES_UNRESOLVED");
        final String tablePath = "/api/v1/database/" + databaseId + "/table/" + tableId;
        final var affectedIdentifiers = new TreeSet<>(local.tableIdentifierIds());
        final var candidateIdentifiers = new TreeSet<>(local.candidateIdentifierIds());
        List<UUID> affectedSubsets = null;
        List<UUID> unresolvedSubsets = null;
        try {
            // The Data Service classifies every stored query, including all historical versions.
            // Neither an uncited query nor a missing query-store row proves the citation unrelated.
            final var response = inventory(data, tablePath + "/purge-subsets" + mode, databaseId, tableId, 1);
            final Set<UUID> seen = new HashSet<>();
            final var affected = ids(response.path("affected"), seen);
            final var unresolved = ids(response.path("unresolved"), seen);
            final var unrelated = ids(response.path("unrelated"), seen);
            for (var citation : local.subsetCitations()) {
                if (affected.contains(citation.queryId())) {
                    affectedIdentifiers.add(citation.identifierId());
                } else if (!unrelated.contains(citation.queryId())) {
                    candidateIdentifiers.add(citation.identifierId());
                }
            }
            affectedSubsets = List.copyOf(affected);
            unresolvedSubsets = List.copyOf(unresolved);
            if (!unresolvedSubsets.isEmpty()) blockers.add("SUBSET_DEPENDENCIES_UNRESOLVED");
        } catch (RestClientException | IllegalArgumentException e) {
            local.subsetCitations().forEach(c -> candidateIdentifiers.add(c.identifierId()));
            blockers.add("SUBSET_INVENTORY_UNAVAILABLE");
        }
        if (!candidateIdentifiers.isEmpty()) blockers.add("IDENTIFIER_DEPENDENCIES_UNRESOLVED");

        Long physicalId = null;
        try {
            final var physical = inventory(data, tablePath + "/purge-blockers" + mode, databaseId, tableId, 1);
            final var id = physical.path("physicalId");
            if (!id.isIntegralNumber() || !id.canConvertToLong()) {
                throw new IllegalArgumentException("Invalid InnoDB table identity");
            }
            physicalId = id.longValue();
            if (physicalId <= 0) {
                blockers.add("PHYSICAL_TABLE_ID_UNKNOWN");
            }
            for (String code : strings(physical.path("blockers"))) {
                blockers.add("DATA_" + code);
            }
        } catch (RestClientException | IllegalArgumentException e) {
            blockers.add("DATA_INVENTORY_UNAVAILABLE");
        }

        ReplicationInventory inventory = null;
        try {
            final var response = inventory(replication, "/api/replication/database/" + databaseId + "/table/" + tableId
                    + "/purge-inventory" + mode, databaseId, tableId, coordinated ? 2 : 1);
            inventory = new ReplicationInventory(strings(response.path("configuredPeerSites")),
                    array(response.path("routes")).size(), array(response.path("deliveries")).size());
            if (coordinated) {
                for (String code : strings(response.path("blockers"))) blockers.add("REPLICATION_" + code);
                if (!response.has("operationId") || !response.has("phase")
                        || response.hasNonNull("phase") && !response.get("phase").isTextual()) {
                    throw new IllegalArgumentException("Invalid replication fence evidence");
                }
                final UUID operation = uuid(response, "operationId");
                final String phase = response.path("phase").textValue();
                if (operation != null || phase != null) {
                    if (operation == null || !("PREPARED".equals(phase) || "COMMITTED".equals(phase))
                            || !metadata.ownsFence(databaseId, tableId, operation)) blockers.add("REPLICATION_FENCE_MISMATCH");
                }
                if (!routesCovered(response.path("routes"), sites, local)) blockers.add("REPLICATION_ROUTES_UNVERIFIED");
                if (!deliveriesCovered(response.path("deliveries"), sites, local)) blockers.add("REPLICATION_DELIVERIES_UNVERIFIED");
            } else {
                if (!inventory.configuredPeerSites().isEmpty()) blockers.add("REPLICATION_PEERS_CONFIGURED");
                if (inventory.routes() > 0) blockers.add("REPLICATION_ROUTES");
                if (inventory.deliveries() > 0) blockers.add("REPLICATION_DELIVERIES");
            }
        } catch (RestClientException | IllegalArgumentException e) {
            blockers.add("REPLICATION_INVENTORY_UNAVAILABLE");
        }
        return new Report(local, affectedSubsets, unresolvedSubsets, List.copyOf(affectedIdentifiers),
                List.copyOf(candidateIdentifiers), inventory, physicalId, List.copyOf(blockers));
    }

    private void addLocalReplicationBlockers(TablePurgeMetadata.Snapshot local, List<String> blockers) {
        if (!local.databaseReplicas().isEmpty() || !local.tableReplicas().isEmpty()) blockers.add("REPLICA_MAPPINGS");
        if (!local.replicationNotificationIds().isEmpty()) blockers.add("METADATA_REPLICATION_NOTIFICATIONS");
        if (!local.replicationCreationIds().isEmpty()) blockers.add("METADATA_REPLICATION_CREATIONS");
        if (configuredMetadataSites.stream().anyMatch(site -> ReplicationSites.isReplica(site, local.localSite()))) {
            blockers.add("METADATA_PEERS_CONFIGURED");
        }
    }

    static String canonical(String site) {
        if (site == null || site.isBlank()) throw new IllegalArgumentException("Missing site URL");
        return new ReplicationPeers(site).requireAllowedSite(site);
    }

    private static void checkMappings(TablePurgeMetadata.Snapshot local, List<PurgeSite> roster, Map<String, PurgeSite> sites) {
        if (roster.size() < 2) throw new IllegalArgumentException("Missing coordinated roster");
        final String here = canonical(local.localSite());
        final String primary = canonical(roster.getFirst().getSite());
        final var self = sites.get(here);
        final boolean expectedReplica = !here.equals(primary);
        if (self == null || !local.databaseId().equals(self.getSiteDatabaseId()) || !local.tableId().equals(self.getSiteTableId())
                || local.replica() != expectedReplica) throw new IllegalArgumentException("Local resource mismatch");
        if (local.replica() && (!primary.equals(canonical(local.databaseOrigin())) || !primary.equals(canonical(local.tableOrigin())))) {
            throw new IllegalArgumentException("Unverified replica origin");
        }

        final Set<String> databases = new HashSet<>(), tables = new HashSet<>();
        for (var entry : local.databaseReplicas()) {
            String site = canonical(entry.site());
            if (!databases.add(site) || !sites.containsKey(site) || !sites.get(site).getSiteDatabaseId().equals(entry.remoteId())) {
                throw new IllegalArgumentException("Unverified database mapping");
            }
        }
        for (var entry : local.tableReplicas()) {
            String site = canonical(entry.site());
            if (!tables.add(site) || !sites.containsKey(site) || !sites.get(site).getSiteTableId().equals(entry.remoteId())) {
                throw new IllegalArgumentException("Unverified table mapping");
            }
        }
        // Participants may have learned only the primary; the primary must corroborate every remote mapping.
        if (!databases.equals(tables) || databases.contains(here)
                || (local.replica() ? !databases.contains(primary) : databases.size() != sites.size() - 1)) {
            throw new IllegalArgumentException("Incomplete replica mappings");
        }
    }

    private static boolean routesCovered(JsonNode routes, Map<String, PurgeSite> sites, TablePurgeMetadata.Snapshot local) {
        for (var route : array(routes)) {
            String transport = route.path("transport").asText();
            // The v2 server also inspects historic broker use. Current Rabbit routes always require drain evidence.
            if (!transport.equals("REST") || !route.path("rabbitHistory").isBoolean() || route.path("rabbitHistory").asBoolean()) return false;
            final String site = canonical(route.path("site").textValue());
            final var target = sites.get(site);
            if (target == null || !local.databaseId().equals(uuid(route, "databaseId"))) return false;
            UUID remote = uuid(route, "remoteDatabaseId");
            if (remote != null && !target.getSiteDatabaseId().equals(remote)) return false;
            if (remote == null && local.databaseReplicas().stream().noneMatch(r -> site.equals(canonical(r.site()))
                    && target.getSiteDatabaseId().equals(r.remoteId()))) return false;
        }
        return true;
    }

    private static boolean deliveriesCovered(JsonNode deliveries, Map<String, PurgeSite> sites, TablePurgeMetadata.Snapshot local) {
        for (var delivery : array(deliveries)) {
            final var target = sites.get(canonical(delivery.path("targetSiteUrl").textValue()));
            if (target == null || uuid(delivery, "id") == null || !delivery.path("retainedPayload").isBoolean()
                    || !Set.of("PENDING", "SUCCEEDED", "FAILED", "CANCELLED").contains(delivery.path("status").asText())) return false;
            final String type = delivery.path("operationType").asText();
            final UUID db = uuid(delivery, "localDatabaseId"), table = uuid(delivery, "localTableId");
            final UUID remoteDb = uuid(delivery, "remoteDatabaseId"), remoteTable = uuid(delivery, "remoteTableId");
            if (type.equals("DATABASE_REPLICA_SYNC") || type.equals("TABLE_REPLICA_SYNC")) {
                // Topology updates store their destination in the local columns and the advertised peer in the remote columns.
                boolean tableSync = type.equals("TABLE_REPLICA_SYNC");
                if (!target.getSiteDatabaseId().equals(db)) return false;
                if (tableSync && (table == null || remoteTable == null) || !tableSync && (table != null || remoteTable != null)) return false;
                boolean concerned = target.getSiteTableId().equals(table);
                long peers = sites.values().stream().filter(peer -> peer != target && peer.getSiteDatabaseId().equals(remoteDb)
                        && concerned == peer.getSiteTableId().equals(remoteTable)).count();
                if (peers != 1) return false;
                final UUID sourceDb = uuid(delivery, "sourceDatabaseId"), sourceTable = uuid(delivery, "sourceTableId");
                if (tableSync && (sourceDb == null) != (sourceTable == null) || !tableSync && sourceTable != null) return false;
                if (sourceDb != null && !local.databaseId().equals(sourceDb)
                        || sourceTable != null && local.tableId().equals(sourceTable) != concerned) return false;
                continue;
            }
            if (!local.databaseId().equals(db) || remoteDb != null && !remoteDb.equals(target.getSiteDatabaseId())) return false;
            switch (type) {
                case "DATABASE_PREPARE", "DATABASE_CREATE", "VIEW_CREATE", "SUBSET_BACKFILL", "TOMBSTONE_INSTALL" -> {
                    if (table != null || remoteTable != null) return false;
                }
                case "TABLE_CREATE", "TABLE_DELETE", "DATA_CREATE", "DATA_UPDATE", "DATA_DELETE", "TIMESTAMP_SYNC", "HISTORY_SYNC" -> {
                    if (table == null) return false;
                    // A known remote ID must agree on whether this job concerns the target table. The v2 outbox
                    // independently proves payload scope and scrubs retained jobs when the fence commits.
                    if (remoteTable != null && local.tableId().equals(table) != target.getSiteTableId().equals(remoteTable)) return false;
                }
                default -> { return false; }
            }
        }
        return true;
    }

    private static UUID uuid(JsonNode node, String field) {
        final var value = node.get(field);
        if (value == null || value.isNull()) return null;
        final String text = value.asText("");
        final UUID id = UUID.fromString(text);
        if (!id.toString().equalsIgnoreCase(text)) throw new IllegalArgumentException("Invalid UUID in replication inventory");
        return id;
    }

    private static JsonNode get(RestTemplate client, String path) {
        final var response = client.exchange(path, HttpMethod.GET, HttpEntity.EMPTY, JsonNode.class);
        if (response.getStatusCode() != HttpStatus.OK || response.getBody() == null) {
            throw new IllegalArgumentException("Missing purge inventory");
        }
        return response.getBody();
    }

    private static JsonNode inventory(RestTemplate client, String path, UUID databaseId, UUID tableId, int version) {
        final var response = get(client, path);
        if (!response.path("version").isIntegralNumber() || !response.path("version").asText().equals(String.valueOf(version))
                || !databaseId.toString().equals(response.path("databaseId").textValue())
                || !tableId.toString().equals(response.path("tableId").textValue())) {
            throw new IllegalArgumentException("Invalid inventory scope or protocol version");
        }
        return response;
    }

    private static Set<UUID> ids(JsonNode node, Set<UUID> seen) {
        final var result = new TreeSet<UUID>();
        for (var item : array(node)) {
            final String value = item.asText("");
            final UUID id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value) || !seen.add(id)) {
                throw new IllegalArgumentException("Invalid or conflicting query ID");
            }
            result.add(id);
        }
        return result;
    }

    private static JsonNode array(JsonNode node) {
        if (!node.isArray()) throw new IllegalArgumentException("Invalid inventory list");
        return node;
    }

    private static List<String> strings(JsonNode node) {
        final var result = new ArrayList<String>();
        for (var item : array(node)) {
            if (!item.isTextual() || item.textValue().isBlank()) throw new IllegalArgumentException("Invalid entry");
            result.add(item.textValue());
        }
        return List.copyOf(result);
    }
}
