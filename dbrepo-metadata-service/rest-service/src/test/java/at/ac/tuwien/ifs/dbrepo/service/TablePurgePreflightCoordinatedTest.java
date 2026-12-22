package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TablePurgePreflightCoordinatedTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PurgeSite a = site("https://a.example"), b = site("https://b.example"), c = site("https://c.example");
    private final TablePurgeMetadata metadata = mock(TablePurgeMetadata.class);
    private final RestTemplate data = new RestTemplate(), replication = new RestTemplate();
    private final MockRestServiceServer storage = MockRestServiceServer.bindTo(data).build();
    private final MockRestServiceServer transport = MockRestServiceServer.bindTo(replication).build();
    private final TablePurgePreflightService service = new TablePurgePreflightService(metadata, data, replication,
            "https://b.example,https://unrelated.example");
    private static PurgeSite site(String url) { return new PurgeSite(url, UUID.randomUUID(), UUID.randomUUID()); }

    private TablePurgeMetadata.Snapshot snapshot(PurgeSite self, List<PurgeSite> known) {
        return new TablePurgeMetadata.Snapshot(self.getSiteDatabaseId(), self.getSiteTableId(), "readings", Instant.EPOCH,
                self.getSite(), a.getSite(), a.getSite(), !self.getSite().equals(a.getSite()),
                known.stream().map(p -> new TablePurgeMetadata.Replica(p.getSite(), p.getSiteDatabaseId())).toList(),
                known.stream().map(p -> new TablePurgeMetadata.Replica(p.getSite(), p.getSiteTableId())).toList(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
    }

    private ObjectNode scoped(PurgeSite site, int version) {
        return json.createObjectNode().put("version", version).put("databaseId", site.getSiteDatabaseId().toString())
                .put("tableId", site.getSiteTableId().toString());
    }

    private ObjectNode replicationInventory(PurgeSite self) {
        final var value = scoped(self, 2);
        value.putArray("configuredPeerSites").add("https://unrelated.example");
        value.putArray("routes");
        value.putArray("deliveries");
        value.putArray("blockers");
        value.putNull("phase");
        value.putNull("operationId");
        return value;
    }

    private TablePurgePreflightService.Report inspect(PurgeSite self, List<PurgeSite> roster, ObjectNode inventory,
                                                       String... physicalBlockers) throws Exception {
        final String path = "/api/v1/database/" + self.getSiteDatabaseId() + "/table/" + self.getSiteTableId();
        final var subsets = scoped(self, 1);
        for (String list : List.of("affected", "unresolved", "unrelated")) subsets.putArray(list);
        final var physical = scoped(self, 1).put("physicalId", 42);
        physical.putPOJO("blockers", List.of(physicalBlockers));
        storage.expect(requestTo(path + "/purge-subsets?coordinated=true")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(subsets.toString(), MediaType.APPLICATION_JSON));
        storage.expect(requestTo(path + "/purge-blockers?coordinated=true")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(physical.toString(), MediaType.APPLICATION_JSON));
        transport.expect(requestTo("/api/replication/database/" + self.getSiteDatabaseId() + "/table/"
                        + self.getSiteTableId() + "/purge-inventory?coordinated=true")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(inventory.toString(), MediaType.APPLICATION_JSON));
        return service.inspectCoordinated(self.getSiteDatabaseId(), self.getSiteTableId(), roster);
    }

    @BeforeEach
    void knownSites() throws Exception {
        when(metadata.inspect(a.getSiteDatabaseId(), a.getSiteTableId())).thenReturn(snapshot(a, List.of(b)));
        when(metadata.inspect(b.getSiteDatabaseId(), b.getSiteTableId())).thenReturn(snapshot(b, List.of(a)));
    }

    @Test
    void validatesQueuedRestDeliveryAndRetainsOtherAllowlistedSites() throws Exception {
        var inv = replicationInventory(a);
        inv.withArray("routes").addObject().put("databaseId", a.getSiteDatabaseId().toString())
                .put("site", b.getSite()).put("transport", "REST").put("rabbitHistory", false).putNull("remoteDatabaseId");
        inv.withArray("deliveries").addObject().put("id", UUID.randomUUID().toString()).put("targetSiteUrl", b.getSite())
                .put("operationType", "DATA_UPDATE").put("status", "PENDING").put("retainedPayload", true)
                .put("localDatabaseId", a.getSiteDatabaseId().toString()).put("localTableId", a.getSiteTableId().toString())
                .put("remoteDatabaseId", b.getSiteDatabaseId().toString()).put("remoteTableId", b.getSiteTableId().toString());
        final var report = inspect(a, List.of(a, b), inv);
        assertEquals(List.of(), report.blockers());
        assertEquals(42L, report.physicalId());
    }

    @Test
    void unrelatedTopologyUpdatesCanContinueWithMappedOwnerAndDestination() throws Exception {
        var inv = replicationInventory(a);
        UUID other = UUID.randomUUID(), otherRemote = UUID.randomUUID();
        inv.withArray("deliveries").addObject().put("id", UUID.randomUUID().toString()).put("targetSiteUrl", b.getSite())
                .put("operationType", "TABLE_REPLICA_SYNC").put("status", "PENDING").put("retainedPayload", true)
                .put("localDatabaseId", b.getSiteDatabaseId().toString()).put("localTableId", otherRemote.toString())
                .put("remoteDatabaseId", a.getSiteDatabaseId().toString()).put("remoteTableId", other.toString())
                .put("sourceDatabaseId", a.getSiteDatabaseId().toString()).put("sourceTableId", other.toString());
        assertTrue(inspect(a, List.of(a, b), inv).blockers().isEmpty());
    }

    @Test
    void remoteTargetIdentityMustAgreeWithTheLocalTable() throws Exception {
        var inv = replicationInventory(a);
        inv.withArray("deliveries").addObject().put("id", UUID.randomUUID().toString()).put("targetSiteUrl", b.getSite())
                .put("operationType", "DATA_UPDATE").put("status", "PENDING").put("retainedPayload", true)
                .put("localDatabaseId", a.getSiteDatabaseId().toString()).put("localTableId", UUID.randomUUID().toString())
                .put("remoteDatabaseId", b.getSiteDatabaseId().toString()).put("remoteTableId", b.getSiteTableId().toString());
        assertEquals(List.of("REPLICATION_DELIVERIES_UNVERIFIED"), inspect(a, List.of(a, b), inv).blockers());
    }

    @Test
    void participantCorroboratesOriginWithoutNeedingDirectThirdSiteMapping() throws Exception {
        assertTrue(inspect(b, List.of(a, b, c), replicationInventory(b)).blockers().isEmpty());
    }

    @Test
    void primaryCannotAddAnUnmappedSiteToTheRoster() throws Exception {
        assertTrue(inspect(a, List.of(a, b, c), replicationInventory(a)).blockers().contains("ROSTER_MAPPINGS_UNVERIFIED"));
    }

    @Test
    void conflictingReplicaIdsBlockEvenWhenTheSiteUrlMatches() throws Exception {
        var wrong = new PurgeSite(b.getSite(), b.getSiteDatabaseId(), UUID.randomUUID());
        assertTrue(inspect(a, List.of(a, wrong), replicationInventory(a)).blockers().contains("ROSTER_MAPPINGS_UNVERIFIED"));
    }

    @Test
    void requiresTransportProofAndExactDeliveryScopeAndKeepsPhysicalBlockers() throws Exception {
        var inv = replicationInventory(a);
        inv.withArray("routes").addObject().put("databaseId", a.getSiteDatabaseId().toString())
                .put("site", b.getSite()).put("transport", "REST").put("rabbitHistory", true);
        inv.withArray("deliveries").addObject().put("targetSiteUrl", c.getSite()).put("operationType", "TABLE_CREATE");
        inv.withArray("blockers").add("rabbitmq_pending_delivery_unproven");
        assertEquals(List.of("DATA_direct_sql_writer_grants", "REPLICATION_rabbitmq_pending_delivery_unproven",
                "REPLICATION_ROUTES_UNVERIFIED", "REPLICATION_DELIVERIES_UNVERIFIED"),
                inspect(a, List.of(a, b), inv, "direct_sql_writer_grants").blockers());
    }

    @Test
    void foreignOperationCannotAuthorizePreparation() throws Exception {
        var inv = replicationInventory(a).put("phase", "PREPARED").put("operationId", UUID.randomUUID().toString());
        assertEquals(List.of("REPLICATION_FENCE_MISMATCH"), inspect(a, List.of(a, b), inv).blockers());
    }

    @Test
    void rejectsLegacyInventoryEvenWhenEverythingLooksEmpty() throws Exception {
        assertEquals(List.of("REPLICATION_INVENTORY_UNAVAILABLE"),
                inspect(a, List.of(a, b), replicationInventory(a).put("version", 1)).blockers());
    }
}
