package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.cache.DatabaseCacheRepository;
import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.test.BaseTest;
import at.ac.tuwien.ifs.dbrepo.metadata.ContainerRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.LicenseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.ReplicationNotificationOutbox;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.ReplicationNotificationType;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.ReplicationNotificationStatus;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicationCreation;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Transactional
class TablePurgePreflightMetadataTest extends BaseTest {
    @MockitoBean DatabaseCacheRepository cache;
    @Autowired TablePurgeMetadata preflight;
    @Autowired LicenseRepository licenses;
    @Autowired ContainerRepository containers;
    @Autowired DatabaseRepository databases;
    @Autowired EntityManager metadata;

    @Test
    void includesArchivedViewsAndDatabaseCitationsButOnlyTargetsTheTableCitation() throws Exception {
        licenses.save(LICENSE_1);
        containers.save(CONTAINER_1);
        VIEW_1.setArchivedAt(Instant.EPOCH);
        TABLE_1.setArchivedAt(Instant.EPOCH);
        databases.saveAndFlush(DATABASE_1);
        final UUID orphanNotification = UUID.randomUUID();
        metadata.persist(ReplicationNotificationOutbox.builder().id(orphanNotification).aggregateId(UUID.randomUUID())
                .notificationType(ReplicationNotificationType.TABLE_CREATE).httpMethod("POST")
                .path("/api/replication/table").payload("{}").attempts(0).build());
        metadata.flush();
        metadata.clear();

        final var report = preflight.inspect(DATABASE_1_ID, TABLE_1_ID);
        assertEquals(Instant.EPOCH, report.archivedAt());
        assertTrue(report.tableIdentifierIds().contains(IDENTIFIER_4_ID));
        assertTrue(report.candidateIdentifierIds().contains(IDENTIFIER_1_ID));
        assertTrue(report.candidateViewIds().contains(VIEW_1_ID));
        assertTrue(report.replicationNotificationIds().contains(orphanNotification));
        assertTrue(report.replicationCreationIds().isEmpty());
        assertThrows(TableNotFoundException.class, () -> preflight.inspect(DATABASE_2_ID, TABLE_1_ID));
    }

    @Test
    void confirmsRetainedSchemaIntentsAndRejectsPendingOrUnmappedNotificationTargets() throws Exception {
        licenses.save(LICENSE_1);
        containers.save(CONTAINER_1);
        databases.saveAndFlush(DATABASE_1);
        final var peer = new PurgeSite("https://peer.example", UUID.randomUUID(), UUID.randomUUID());
        final var sites = Map.of(peer.getSite(), peer);
        final var notice = ReplicationNotificationOutbox.builder().aggregateId(TABLE_1_ID)
                .notificationType(ReplicationNotificationType.TABLE_CREATE).httpMethod("POST")
                .path("/api/replication/table").payload("""
                        {"databaseId":"%s","creationId":"%s","replicas":[{"url":"%s","replicaDatabaseId":"%s"}]}
                        """.formatted(DATABASE_1_ID, TABLE_1_ID, peer.getSite(), peer.getSiteDatabaseId()))
                .status(ReplicationNotificationStatus.SUCCEEDED).attempts(1).build();
        metadata.persist(notice);
        metadata.persist(ReplicationCreation.builder().kind("TABLE").id(TABLE_1_ID).parentId(DATABASE_1_ID)
                .physicalName(TABLE_1.getInternalName()).payloadHash("schema").build());
        metadata.flush();
        final var snapshot = preflight.inspect(DATABASE_1_ID, TABLE_1_ID);
        assertTrue(preflight.coordinatedHistoryBlockers(snapshot, sites).isEmpty());
        assertEquals(List.of("METADATA_REPLICATION_NOTIFICATION_UNVERIFIED"), preflight.coordinatedHistoryBlockers(snapshot, Map.of()));
        notice.setStatus(ReplicationNotificationStatus.FAILED);
        assertEquals(List.of("METADATA_REPLICATION_NOTIFICATION_UNVERIFIED"), preflight.coordinatedHistoryBlockers(snapshot, sites));
    }
}
