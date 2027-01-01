package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.cache.DatabaseCacheRepository;
import at.ac.tuwien.ifs.dbrepo.core.api.identifier.IdentifierDto;
import at.ac.tuwien.ifs.dbrepo.core.api.identifier.IdentifierTypeDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.IdentifierStatusType;
import at.ac.tuwien.ifs.dbrepo.core.exception.MalformedException;
import at.ac.tuwien.ifs.dbrepo.core.test.BaseTest;
import at.ac.tuwien.ifs.dbrepo.endpoints.IdentifierEndpoint;
import at.ac.tuwien.ifs.dbrepo.gateway.SearchServiceGateway;
import at.ac.tuwien.ifs.dbrepo.metadata.ContainerRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.LicenseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TablePurgeJobRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.List;

import static org.hamcrest.Matchers.endsWith;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class CitationTombstoneTest extends BaseTest {

    @Autowired private IdentifierEndpoint identifierEndpoint;
    @Autowired private MockMvc mvc;
    @Autowired private IdentifierService identifierService;
    @Autowired private TablePurgeJobRepository purgeJobs;
    @Autowired private DatabaseRepository databases;
    @Autowired private ContainerRepository containers;
    @Autowired private LicenseRepository licenses;
    @MockitoBean private DatabaseCacheRepository cache;
    @MockitoBean private at.ac.tuwien.ifs.dbrepo.gateway.DataServiceGateway data;
    @MockitoBean private SearchServiceGateway search;
    @MockitoBean private TablePurgeScheduler scheduler;

    @BeforeEach
    void seed() {
        IDENTIFIER_4.setDoi("10.12345/survey");
        licenses.save(LICENSE_1);
        containers.save(CONTAINER_1);
        databases.saveAndFlush(DATABASE_1);
    }

    @Test
    public void publishedCitationResolvesAfterPurgeAndRetainsFirstPurgeTime() throws Exception {
        final Instant purged = Instant.parse("2026-01-03T02:01:00Z");
        identifierService.markDataUnavailable(DATABASE_1_ID, List.of(IDENTIFIER_4_ID, IDENTIFIER_1_ID), purged);
        identifierService.markDataUnavailable(DATABASE_1_ID, List.of(IDENTIFIER_4_ID), purged.plusSeconds(60));

        final IdentifierDto record = (IdentifierDto) identifierEndpoint.find(IDENTIFIER_4_ID, "application/json", null).getBody();
        assertNotNull(record);
        assertEquals(purged, record.getDataUnavailableAt());
        assertEquals("10.12345/survey", record.getDoi());
        assertEquals(IDENTIFIER_4.getTitles().getFirst().getTitle(), record.getTitles().getFirst().getTitle());
        assertNull(record.getLinks().getData());
        assertEquals("/pid/" + IDENTIFIER_4_ID, record.getLinks().getSelfHtml());
        assertNull(identifierService.find(IDENTIFIER_1_ID).getDataUnavailableAt());
        assertEquals(IdentifierStatusType.PUBLISHED, identifierService.find(IDENTIFIER_4_ID).getStatus());
        final String path = "/api/v1/identifier/" + IDENTIFIER_4_ID;
        mvc.perform(get(path).accept("text/html"))
                .andExpect(status().isMovedPermanently())
                .andExpect(header().string(HttpHeaders.LOCATION, endsWith("/table/" + TABLE_1_ID + "/info?pid=" + IDENTIFIER_4_ID)));
        mvc.perform(get(path).accept("application/json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data_unavailable_at").exists())
                .andExpect(jsonPath("$.links.data").doesNotExist());
        mvc.perform(get(path).accept("application/ld+json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasPart").isEmpty())
                .andExpect(jsonPath("$.distribution").doesNotExist());
        assertEquals(200, identifierEndpoint.find(IDENTIFIER_4_ID, "text/bibliography", null).getStatusCode().value());
        assertThrows(MalformedException.class, () -> identifierService.save(DATABASE_1, USER_1_USERNAME, IDENTIFIER_4_SAVE_DTO));
    }

    @Test
    public void purgeClaimPreventsNewTableCitationsAndPublicationOfExistingDrafts() {
        purgeJobs.saveAndFlush(new TablePurgeJob(DATABASE_1_ID, TABLE_1_ID, USER_1_USERNAME, "retention expired"));
        IDENTIFIER_1_CREATE_DTO.setType(IdentifierTypeDto.TABLE);
        IDENTIFIER_1_CREATE_DTO.setTableId(TABLE_1_ID);
        assertThrows(MalformedException.class, () -> identifierService.create(DATABASE_1, USER_1_USERNAME, IDENTIFIER_1_CREATE_DTO));
        assertThrows(MalformedException.class, () -> identifierService.publish(IDENTIFIER_4));
    }

    @Test
    @Transactional
    void indirectSubsetCitationRetainsSelectionTimeQueryAndResultFingerprint() throws Exception {
        identifierService.find(IDENTIFIER_2_ID).setStatus(IdentifierStatusType.PUBLISHED);
        final var at = Instant.parse("2026-01-03T02:01:00Z");
        identifierService.markDataUnavailable(DATABASE_1_ID, List.of(IDENTIFIER_2_ID), at);

        mvc.perform(get("/api/v1/identifier/" + IDENTIFIER_2_ID).accept("application/json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data_unavailable_at").exists())
                .andExpect(jsonPath("$.query_id").value(QUERY_1_ID.toString()))
                .andExpect(jsonPath("$.query").value(IDENTIFIER_2.getQuery()))
                .andExpect(jsonPath("$.execution").exists())
                .andExpect(jsonPath("$.result_hash").value(IDENTIFIER_2_RESULT_HASH))
                .andExpect(jsonPath("$.links.data").doesNotExist());
        assertNull(identifierService.find(IDENTIFIER_4_ID).getDataUnavailableAt());
    }

    @Test
    @Transactional
    void refusedPurgeLeavesExistingCitationTargetsAvailable() throws Exception {
        final var job = new TablePurgeJob(DATABASE_1_ID, TABLE_1_ID, USER_1_USERNAME, "withdrawal");
        job.authorize(42, List.of(QUERY_1_ID), List.of(IDENTIFIER_2_ID));
        job.block("Unresolved dependency found before erasure");
        purgeJobs.saveAndFlush(job);
        assertEquals(IdentifierStatusType.PUBLISHED, identifierService.publish(IDENTIFIER_4).getStatus());
        IDENTIFIER_2.setResultHash("v2:verified");
        assertEquals(IdentifierStatusType.PUBLISHED, identifierService.publish(IDENTIFIER_2).getStatus());
    }

    @Test
    public void completedPurgeBlocksAffectedSubsetPublication() {
        final var job = new TablePurgeJob(DATABASE_1_ID, TABLE_1_ID, USER_1_USERNAME, "retention expired");
        job.getAffectedSubsets().add(QUERY_1_ID);
        job.complete(Instant.now());
        purgeJobs.saveAndFlush(job);
        assertThrows(MalformedException.class, () -> identifierService.publish(IDENTIFIER_2));
    }

    @Test
    public void activePurgePreventsNewPossibleIndirectCitations() {
        purgeJobs.saveAndFlush(new TablePurgeJob(DATABASE_1_ID, TABLE_1_ID, USER_1_USERNAME, "retention expired"));
        assertThrows(MalformedException.class, () -> identifierService.publish(IDENTIFIER_2));
        assertThrows(MalformedException.class, () -> identifierService.publish(IDENTIFIER_3));
        assertThrows(MalformedException.class, () -> identifierService.publish(IDENTIFIER_1));
    }

    @Test
    @Transactional
    void reuseVerifiedSubsetAndRejectUnverifiableHistory() throws Exception {
        assertThrows(MalformedException.class, () -> identifierService.publish(IDENTIFIER_2));
        IDENTIFIER_2.setResultHash("v2:verified");
        var first = identifierService.publish(IDENTIFIER_2);
        var duplicate = IDENTIFIER_2.toBuilder().status(IdentifierStatusType.DRAFT)
                .id(java.util.UUID.randomUUID()).build();
        assertEquals(first.getId(), identifierService.publish(duplicate).getId());
        org.mockito.Mockito.verify(data).verifySubset(DATABASE_1_ID, QUERY_1_ID, "v2:verified", IDENTIFIER_2_RESULT_NUMBER);
    }

}
