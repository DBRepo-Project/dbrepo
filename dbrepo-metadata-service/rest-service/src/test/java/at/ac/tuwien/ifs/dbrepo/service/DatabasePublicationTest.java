package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.cache.DatabaseCacheRepository;
import at.ac.tuwien.ifs.dbrepo.core.api.database.PublishDatabaseDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.DatabasePublicationDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.PublicationState;
import at.ac.tuwien.ifs.dbrepo.core.exception.SearchServiceException;
import at.ac.tuwien.ifs.dbrepo.core.mapper.MetadataMapper;
import at.ac.tuwien.ifs.dbrepo.core.test.BaseTest;
import at.ac.tuwien.ifs.dbrepo.gateway.SearchServiceGateway;
import at.ac.tuwien.ifs.dbrepo.metadata.ContainerRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.IdentifierRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = "dbrepo.baseUrl=https://example.org/")
@org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class DatabasePublicationTest extends BaseTest {
    @Autowired org.springframework.test.web.servlet.MockMvc mvc;
    @Autowired DatabasePublicationService publications;
    @Autowired ContainerRepository containers;
    @Autowired DatabaseRepository databases;
    @Autowired IdentifierRepository identifiers;
    @Autowired DatabaseReplicaService replicas;
    @Autowired MetadataMapper mapper;
    @Autowired TransactionTemplate transactions;
    @MockitoBean SearchServiceGateway search;
    @MockitoBean DatabaseCacheRepository cache;

    private final PublishDatabaseDto metadata = new PublishDatabaseDto("Air quality", "Research group", "University");

    @BeforeEach
    void prepare() {
        CONTAINER_1.getDatabases().clear();
        containers.save(CONTAINER_1);
        DATABASE_1.getIdentifiers().clear();
        DATABASE_1.getSubsets().clear();
        DATABASE_1.getTables().clear();
        DATABASE_1.getViews().clear();
        DATABASE_1.setCreationLocation("https://example.org");
        DATABASE_1.setPublicationState(PublicationState.DRAFT);
        DATABASE_1.setIsPublic(false);
        DATABASE_1.setIsSchemaPublic(false);
        databases.save(DATABASE_1);
    }

    @Test
    void concurrentPublicationAndRetryKeepOneRestrictedRecord() throws Exception {
        final CountDownLatch start = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Database> request = () -> {
                start.await();
                return publications.publish(DATABASE_1_ID, DATABASE_1.getOwnedBy(), metadata);
            };
            var first = threads.submit(request);
            var second = threads.submit(request);
            start.countDown();
            final Database db = first.get(15, TimeUnit.SECONDS);
            final Database retry = second.get(15, TimeUnit.SECONDS);
            assertEquals(db.getFirstPublishedAt(), retry.getFirstPublishedAt());
            assertEquals(db.getRecordUrl(), retry.getRecordUrl());
            assertFalse(db.getIsPublic());
            assertFalse(db.getIsSchemaPublic());
            assertEquals(1, identifiers.count());
            transactions.executeWithoutResult(status -> {
                var stored = databases.findById(DATABASE_1_ID).orElseThrow();
                var event = DatabasePublicationService.snapshot(stored);
                assertEquals(metadata, event.metadata());
                assertEquals("https://example.org/pid/" + event.id(), event.recordUrl());
                var record = stored.getIdentifiers().get(0);
                assertEquals("https://example.org/record/" + event.id(), mapper.identifierToLocationUrl("https://example.org/", record));
                assertEquals(event.recordUrl(), mapper.identifierToLdDatasetDto(record, "https://example.org").getUrl());
                DatabasePublicationService.verifyReplay(stored, event);
                var other = new DatabasePublicationDto(UUID.randomUUID(), event.publishedAt(), event.recordUrl(), metadata);
                assertThrows(ResponseStatusException.class, () -> DatabasePublicationService.verifyReplay(stored, other));
            });
        }
    }

    @Test
    void draftCannotLeakThroughVisibilityOrReplicationAndNonOwnersCannotPublish() {
        assertThrows(ResponseStatusException.class, () -> DatabasePublicationService.requirePrivateDraft(DATABASE_1, false, true));
        assertThrows(ResponseStatusException.class, () -> replicas.request(DATABASE_1, "https://target.example"));
        assertThrows(ResponseStatusException.class, () -> publications.publish(DATABASE_1_ID, "another-owner", metadata));
        assertEquals(0, identifiers.count());
        verifyNoInteractions(search);
    }

    @Test
    void rollbackDoesNotConsumeThePublication() throws Exception {
        when(search.update(any())).thenThrow(SearchServiceException.class);
        assertThrows(SearchServiceException.class, () -> publications.publish(DATABASE_1_ID, DATABASE_1.getOwnedBy(), metadata));
        assertEquals(0, identifiers.count());
        assertTrue(databases.findById(DATABASE_1_ID).orElseThrow().isDraft());
    }

    @Test
    void restrictedRecordCanBeResolvedWithoutDatabaseAccess() throws Exception {
        var db = publications.publish(DATABASE_1_ID, DATABASE_1.getOwnedBy(), metadata);
        String id = db.getRecordUrl().substring(db.getRecordUrl().lastIndexOf('/') + 1);
        String path = "/api/v1/identifier/" + id;
        mvc.perform(get(path).accept("application/json")).andExpect(status().isOk())
                .andExpect(jsonPath("$.record_url").value(db.getRecordUrl()))
                .andExpect(jsonPath("$.titles[0].title").value(metadata.title()));
        mvc.perform(get(path).accept("application/ld+json")).andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value(db.getRecordUrl()));
        mvc.perform(get(path).accept("text/html")).andExpect(status().isMovedPermanently())
                .andExpect(header().string("Location", org.hamcrest.Matchers.endsWith("/record/" + id)));
        mvc.perform(get("/api/v1/database/" + DATABASE_1_ID)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/oai").param("verb", "GetRecord").param("metadataPrefix", "oai_dc")
                        .param("identifier", "oai:" + id).accept("text/xml"))
                .andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString(db.getRecordUrl())));
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void replicaKeepsTheOriginalIdentifierAndTime() throws Exception {
        var replica = DATABASE_1.toBuilder().id(UUID.randomUUID()).internalName("replica")
                .publicationState(PublicationState.LEGACY_REVIEW).creationLocation("https://source.example")
                .accesses(new java.util.LinkedList<>()).identifiers(new java.util.LinkedList<>()).build();
        replica = databases.saveAndFlush(replica);
        UUID id = UUID.randomUUID();
        var event = new DatabasePublicationDto(id, java.time.Instant.parse("2026-03-10T12:15:55.123456Z"),
                "https://source.example/pid/" + id, metadata);
        publications.receive(replica, event);
        publications.receive(replica, event);
        assertEquals(event, DatabasePublicationService.snapshot(replica));
        assertEquals(1, identifiers.count());
    }

}
