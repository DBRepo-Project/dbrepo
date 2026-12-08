package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationSites;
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
        final var local = metadata.inspect(databaseId, tableId);
        final var blockers = new ArrayList<String>();
        if (local.archivedAt() == null) blockers.add("TABLE_ACTIVE");
        if (local.replica()) blockers.add("REPLICA");
        if (local.localSite() == null || local.localSite().isBlank()
                || ReplicationSites.isReplica(local.localSite(), local.localSite())) blockers.add("LOCAL_SITE_UNKNOWN");
        if (!local.databaseReplicas().isEmpty() || !local.tableReplicas().isEmpty()) blockers.add("REPLICA_MAPPINGS");
        if (!local.replicationNotificationIds().isEmpty()) blockers.add("METADATA_REPLICATION_NOTIFICATIONS");
        if (!local.replicationCreationIds().isEmpty()) blockers.add("METADATA_REPLICATION_CREATIONS");
        if (configuredMetadataSites.stream().anyMatch(site -> ReplicationSites.isReplica(site, local.localSite()))) {
            blockers.add("METADATA_PEERS_CONFIGURED");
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
            final var response = inventory(data, tablePath + "/purge-subsets", databaseId, tableId);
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
            final var physical = inventory(data, tablePath + "/purge-blockers", databaseId, tableId);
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
                    + "/purge-inventory", databaseId, tableId);
            inventory = new ReplicationInventory(strings(response.path("configuredPeerSites")),
                    array(response.path("routes")).size(), array(response.path("deliveries")).size());
            if (!inventory.configuredPeerSites().isEmpty()) blockers.add("REPLICATION_PEERS_CONFIGURED");
            if (inventory.routes() > 0) blockers.add("REPLICATION_ROUTES");
            if (inventory.deliveries() > 0) blockers.add("REPLICATION_DELIVERIES");
        } catch (RestClientException | IllegalArgumentException e) {
            blockers.add("REPLICATION_INVENTORY_UNAVAILABLE");
        }
        return new Report(local, affectedSubsets, unresolvedSubsets, List.copyOf(affectedIdentifiers),
                List.copyOf(candidateIdentifiers), inventory, physicalId, List.copyOf(blockers));
    }

    private static JsonNode get(RestTemplate client, String path) {
        final var response = client.exchange(path, HttpMethod.GET, HttpEntity.EMPTY, JsonNode.class);
        if (response.getStatusCode() != HttpStatus.OK || response.getBody() == null) {
            throw new IllegalArgumentException("Missing purge inventory");
        }
        return response.getBody();
    }

    private static JsonNode inventory(RestTemplate client, String path, UUID databaseId, UUID tableId) {
        final var response = get(client, path);
        if (!response.path("version").isIntegralNumber() || !response.path("version").asText().equals("1")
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
