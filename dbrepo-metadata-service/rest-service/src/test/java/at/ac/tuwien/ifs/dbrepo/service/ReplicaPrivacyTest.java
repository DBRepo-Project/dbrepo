package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.cache.DatabaseCacheRepository;
import at.ac.tuwien.ifs.dbrepo.cache.TableCacheRepository;
import at.ac.tuwien.ifs.dbrepo.cache.ViewCacheRepository;
import at.ac.tuwien.ifs.dbrepo.core.api.database.CreateDatabaseDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.CreateTableDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.constraints.CreateTableConstraintsDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.test.BaseTest;
import at.ac.tuwien.ifs.dbrepo.gateway.DataServiceGateway;
import at.ac.tuwien.ifs.dbrepo.gateway.SearchServiceGateway;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = "dbrepo.replication.privateReplicas=true")
class ReplicaPrivacyTest extends BaseTest {
    @Autowired DatabaseService databases;
    @Autowired TableService tables;
    @Autowired ViewService views;
    @MockitoBean DatabaseRepository repository;
    @MockitoBean ReplicationService replication;
    @MockitoBean PurgeBootstrapService bootstrap;
    @MockitoBean ReplicaTopologyGuard topology;
    @MockitoBean DataServiceGateway data;
    @MockitoBean SearchServiceGateway search;
    @MockitoBean DatabaseCacheRepository databaseCache;
    @MockitoBean TableCacheRepository tableCache;
    @MockitoBean ViewCacheRepository viewCache;

    @BeforeEach
    void setUpServices() {
        when(repository.save(any(Database.class))).thenAnswer(call -> call.getArgument(0));
        when(replication.reserveCreation(anyString(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> UUID.randomUUID());
    }

    @Test
    void incomingPublicDatabaseIsPrivateFromCreationAndSourcePayloadIsPreserved() throws Exception {
        final var source = CreateDatabaseDto.builder().name("Source").cid(CONTAINER_1_ID)
                .isPublic(true).isSchemaPublic(true).creationLocation("https://source.example").build();
        final var replica = databases.create(CONTAINER_1, source, USER_1_DTO, UUID.randomUUID());
        assertTrue(replica.isReplicaPrivate());
        assertFalse(replica.getIsPublic());
        assertFalse(replica.getIsSchemaPublic());
        assertFalse(replica.getIsDashboardEnabled());
        assertTrue(source.getIsPublic());
        assertTrue(source.getIsSchemaPublic());
        assertChildVisibility(replica, false);
        final var primary = databases.create(CONTAINER_1, source, USER_1_DTO);
        assertFalse(primary.isReplicaPrivate());
        assertTrue(primary.isDraft());
        assertFalse(primary.getIsPublic());
        assertFalse(primary.getIsSchemaPublic());
        assertTrue(primary.getReplicaUrls().isEmpty());
        assertNull(primary.getFirstPublishedAt());
        assertNull(primary.getRecordUrl());
    }

    @Test
    void restrictingExistingReplicaAlsoProtectsItsNextTableAndView() throws Exception {
        final var replica = DATABASE_1.toBuilder().tables(new ArrayList<>())
                .views(new ArrayList<>()).isPublic(true).isSchemaPublic(true).build();
        assertChildVisibility(replica, true);
        final var table = replica.getTables().getFirst();
        final var view = replica.getViews().getFirst();
        databases.restrictReplica(replica);
        assertTrue(replica.isReplicaPrivate());
        assertFalse(replica.getIsPublic());
        assertFalse(replica.getIsSchemaPublic());
        assertFalse(replica.getIsDashboardEnabled());
        assertFalse(table.getIsPublic());
        assertFalse(table.getIsSchemaPublic());
        assertFalse(view.getIsPublic());
        assertFalse(view.getIsSchemaPublic());
        verify(tableCache).deleteAllById(List.of(table.getId()));
        verify(viewCache).deleteAllById(List.of(view.getId()));
        assertChildVisibility(replica, false);
    }

    private void assertChildVisibility(Database database, boolean expected) throws Exception {
        final var sourceTable = CreateTableDto.builder().name("Table " + database.getTables().size())
                .isPublic(true).isSchemaPublic(true).columns(List.of()).constraints(CreateTableConstraintsDto.builder()
                        .uniques(List.of()).primaryKey(List.of()).foreignKeys(List.of()).checks(Set.of()).build()).build();
        final var table = tables.createTable(database, sourceTable, USER_1_PRINCIPAL, UUID.randomUUID());
        final var sourceView = VIEW_1_DTO.toBuilder().id(UUID.randomUUID()).isPublic(true).isSchemaPublic(true).build();
        when(data.createViewRaw(database.getId(), sourceView.getInternalName(), sourceView.getQuery())).thenReturn(sourceView);
        final var view = views.createReplicated(database, USER_1_USERNAME, sourceView);
        assertEquals(expected, table.getIsPublic());
        assertEquals(expected, table.getIsSchemaPublic());
        assertEquals(expected, view.getIsPublic());
        assertEquals(expected, view.getIsSchemaPublic());
        assertTrue(sourceTable.getIsPublic());
        assertTrue(sourceView.getIsPublic());
    }
}
