package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.cache.DatabaseCacheRepository;
import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.test.BaseTest;
import at.ac.tuwien.ifs.dbrepo.metadata.ContainerRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.LicenseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.ReplicationNotificationOutbox;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.ReplicationNotificationType;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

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
}
