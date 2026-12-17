package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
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
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class TablePurgePreflightServiceTest {
    private final UUID db = UUID.randomUUID(), table = UUID.randomUUID(), pid = UUID.randomUUID();
    private final String base = "/api/v1/database/" + db;
    private final String subsets = base + "/table/" + table + "/purge-subsets";
    private final String physical = base + "/table/" + table + "/purge-blockers";
    private final String replicationPath = "/api/replication/database/" + db + "/table/" + table + "/purge-inventory";
    private final TablePurgeMetadata metadata = mock(TablePurgeMetadata.class);
    private final RestTemplate data = new RestTemplate(), replication = new RestTemplate();
    private final MockRestServiceServer dataServer = MockRestServiceServer.bindTo(data).build();
    private final MockRestServiceServer replicationServer = MockRestServiceServer.bindTo(replication).build();
    private final TablePurgePreflightService preflight = new TablePurgePreflightService(metadata, data, replication, "");

    private TablePurgeMetadata.Snapshot snapshot(Instant archivedAt, boolean replica, List<UUID> views) {
        return new TablePurgeMetadata.Snapshot(db, table, "readings", archivedAt, "https://local.example", null, null,
                replica, List.of(), List.of(), List.of(pid), List.of(), List.of(), views, List.of(), List.of(), List.of());
    }

    @BeforeEach
    void archived() throws Exception {
        when(metadata.inspect(db, table)).thenReturn(snapshot(Instant.EPOCH, false, List.of()));
    }

    private String replicationJson(String peers, String routes, String deliveries) {
        return """
                {"version":1,"databaseId":"%s","tableId":"%s","configuredPeerSites":%s,"routes":%s,"deliveries":%s}
                """.formatted(db, table, peers, routes, deliveries);
    }

    private String subsetJson(List<UUID> affected, List<UUID> unresolved, List<UUID> unrelated) {
        final var response = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        response.put("version", 1).put("databaseId", db.toString()).put("tableId", table.toString());
        final var a = response.putArray("affected");
        final var u = response.putArray("unresolved");
        final var r = response.putArray("unrelated");
        affected.forEach(id -> a.add(id.toString()));
        unresolved.forEach(id -> u.add(id.toString()));
        unrelated.forEach(id -> r.add(id.toString()));
        return response.toString();
    }

    private void dataResponds(String response, String physicalBlockers) {
        dataServer.expect(requestTo(subsets)).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
        dataServer.expect(requestTo(physical)).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"version":1,"databaseId":"%s","tableId":"%s","physicalId":42,"blockers":%s}
                        """.formatted(db, table, physicalBlockers), MediaType.APPLICATION_JSON));
    }

    private void replicationResponds(String response) {
        replicationServer.expect(requestTo(replicationPath)).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
    }

    @Test
    void snapshotReportsDirectIdentifiersForAnArchivedPrimary() throws Exception {
        dataResponds(subsetJson(List.of(), List.of(), List.of()), "[]");
        replicationResponds(replicationJson("[]", "[]", "[]"));
        final var report = preflight.inspect(db, table);
        assertEquals(List.of(), report.blockers());
        assertEquals(List.of(pid), report.tableIdentifierIds());
        assertEquals(42L, report.physicalId());
        assertEquals(Instant.EPOCH, report.archivedAt());
        assertEquals(List.of(), report.candidateSubsetIds());
        dataServer.verify();
        replicationServer.verify();
    }

    @Test
    void returnsUnresolvedSubsetCandidatesAndBlocksAnyReplicationEvidence() throws Exception {
        final UUID view = UUID.randomUUID(), subset = UUID.randomUUID();
        when(metadata.inspect(db, table)).thenReturn(snapshot(null, true, List.of(view)));
        dataResponds(subsetJson(List.of(), List.of(subset), List.of()), "[\"HISTORY\"]");
        replicationResponds(replicationJson("[\"https://other.example\"]", "[{}]", "[{}]"));
        final var report = preflight.inspect(db, table);
        assertEquals(List.of(view), report.candidateViewIds());
        assertEquals(List.of(subset), report.candidateSubsetIds());
        assertEquals(List.of("TABLE_ACTIVE", "REPLICA", "VIEW_DEPENDENCIES_UNRESOLVED",
                "SUBSET_DEPENDENCIES_UNRESOLVED", "DATA_HISTORY", "REPLICATION_PEERS_CONFIGURED",
                "REPLICATION_ROUTES", "REPLICATION_DELIVERIES"), report.blockers());
    }

    @Test
    void unreachableOrMalformedInventoriesAreNeverReportedAsEmpty() throws Exception {
        dataServer.expect(requestTo(subsets)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        dataServer.expect(requestTo(physical)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        replicationResponds(replicationJson("[]", "[]", "[]").replace(table.toString(), db.toString()));
        final var report = preflight.inspect(db, table);
        assertNull(report.candidateSubsetIds());
        assertNull(report.replicationInventory());
        assertEquals(List.of("SUBSET_INVENTORY_UNAVAILABLE", "DATA_INVENTORY_UNAVAILABLE",
                "REPLICATION_INVENTORY_UNAVAILABLE"), report.blockers());
    }

    @Test
    void rejectsWrongDatabaseSubsetsAndMissingReplicationInventoryFields() throws Exception {
        dataResponds(subsetJson(List.of(), List.of(), List.of()).replace(db.toString(), table.toString()), "[]");
        replicationResponds(replicationJson("[]", "[]", "null"));
        assertEquals(List.of("SUBSET_INVENTORY_UNAVAILABLE", "REPLICATION_INVENTORY_UNAVAILABLE"),
                preflight.inspect(db, table).blockers());
    }

    @Test
    void includesOnlyDirectAndProvenAffectedCitationsForWithdrawal() throws Exception {
        final UUID affected = UUID.randomUUID(), unrelated = UUID.randomUUID();
        final UUID affectedPid = UUID.randomUUID(), unrelatedPid = UUID.randomUUID();
        final var citations = List.of(new TablePurgeMetadata.SubsetCitation(affectedPid, affected),
                new TablePurgeMetadata.SubsetCitation(unrelatedPid, unrelated));
        when(metadata.inspect(db, table)).thenReturn(new TablePurgeMetadata.Snapshot(db, table, "readings",
                Instant.EPOCH, "https://local.example", null, null, false, List.of(), List.of(), List.of(pid),
                List.of(), citations, List.of(), List.of(), List.of(), List.of()));
        dataResponds(subsetJson(List.of(affected), List.of(), List.of(unrelated)), "[]");
        replicationResponds(replicationJson("[]", "[]", "[]"));
        final var report = preflight.inspect(db, table);
        assertEquals(List.of(), report.blockers());
        assertEquals(List.of(affected), report.affectedSubsetIds());
        assertEquals(List.of(pid, affectedPid).stream().sorted().toList(), report.affectedIdentifierIds());
        assertTrue(report.candidateIdentifierIds().isEmpty());
    }

    @Test
    void missingQueryForACitationNeedsResolution() throws Exception {
        final UUID orphanPid = UUID.randomUUID(), missing = UUID.randomUUID();
        when(metadata.inspect(db, table)).thenReturn(new TablePurgeMetadata.Snapshot(db, table, "readings",
                Instant.EPOCH, "https://local.example", null, null, false, List.of(), List.of(), List.of(pid),
                List.of(), List.of(new TablePurgeMetadata.SubsetCitation(orphanPid, missing)), List.of(),
                List.of(), List.of(), List.of()));
        dataResponds(subsetJson(List.of(), List.of(), List.of()), "[]");
        replicationResponds(replicationJson("[]", "[]", "[]"));
        final var report = preflight.inspect(db, table);
        assertEquals(List.of(orphanPid), report.candidateIdentifierIds());
        assertEquals(List.of("IDENTIFIER_DEPENDENCIES_UNRESOLVED"), report.blockers());
    }

    @Test
    void rejectsConflictingDependencyClassificationsEvenForUncitedQueries() throws Exception {
        final UUID query = UUID.randomUUID();
        dataResponds(subsetJson(List.of(query), List.of(), List.of(query)), "[]");
        replicationResponds(replicationJson("[]", "[]", "[]"));
        final var report = preflight.inspect(db, table);
        assertEquals(List.of("SUBSET_INVENTORY_UNAVAILABLE"), report.blockers());
        assertNull(report.affectedSubsetIds());
    }

    @Test
    void missingTableStopsBeforeCallingEitherExternalService() throws Exception {
        when(metadata.inspect(db, table)).thenThrow(new TableNotFoundException("missing"));
        assertThrows(TableNotFoundException.class, () -> preflight.inspect(db, table));
    }
}
