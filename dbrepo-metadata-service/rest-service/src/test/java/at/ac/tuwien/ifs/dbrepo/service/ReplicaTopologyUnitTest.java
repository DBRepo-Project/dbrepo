package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.cache.DatabaseCacheRepository;
import at.ac.tuwien.ifs.dbrepo.cache.TableCacheRepository;
import at.ac.tuwien.ifs.dbrepo.core.api.database.DatabaseUpdateReplicationUrlDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TableUpdateReplicationUrlDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.*;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.Table;
import at.ac.tuwien.ifs.dbrepo.core.exception.MalformedException;
import at.ac.tuwien.ifs.dbrepo.gateway.SearchServiceGateway;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TableRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TablePurgeJobRepository;
import at.ac.tuwien.ifs.dbrepo.service.impl.DatabaseServiceImpl;
import at.ac.tuwien.ifs.dbrepo.service.impl.TableServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReplicaTopologyUnitTest {
    private static final String ORIGIN = "https://source.example", TARGET = "https://new.example";

    @Test
    void delayedReplicaTableCreateCannotReserveAnErasedSourceOrPhysicalName() {
        var databases = mock(DatabaseRepository.class);
        var jobs = mock(TablePurgeJobRepository.class);
        var db = new Database();
        db.setId(UUID.randomUUID());
        var table = UUID.randomUUID();
        when(databases.findForUpdateById(db.getId())).thenReturn(Optional.of(db));
        when(jobs.reservesReplicaTable(db.getId(), table, "target")).thenReturn(true);
        var guard = new ReplicaTopologyGuard(databases, jobs);
        assertEquals(410, assertThrows(ResponseStatusException.class,
                () -> guard.requireTableCreateAllowed(db.getId(), table, "target")).getStatusCode().value());
        var ordered = inOrder(databases, jobs);
        ordered.verify(databases).findForUpdateById(db.getId());
        ordered.verify(jobs).reservesReplicaTable(db.getId(), table, "target");
    }

    @Test
    void existingSecondaryLearnsNewPeerIdsWithoutLosingThePrimaryAndRejectsUnknownSites() throws Exception {
        final var databases = mock(DatabaseRepository.class);
        final var tables = mock(TableRepository.class);
        final var purgeJobs = mock(TablePurgeJobRepository.class);
        final var guard = new ReplicaTopologyGuard(databases, purgeJobs);
        final var search = mock(SearchServiceGateway.class);
        final var cache = mock(DatabaseCacheRepository.class);
        final var tableCache = mock(TableCacheRepository.class);
        final var dbService = new DatabaseServiceImpl(null, null, databases, null, search, cache);
        final var tableService = new TableServiceImpl(null, null, null, databases, tables, search, cache, tableCache);
        for (var service : List.of(dbService, tableService)) {
            ReflectionTestUtils.setField(service, "replicaTopology", guard);
            ReflectionTestUtils.setField(service, "allowedSites", ORIGIN + "," + TARGET);
        }
        final var database = new Database();
        database.setId(UUID.randomUUID()); database.setCreationLocation(ORIGIN);
        final UUID sourceId = UUID.randomUUID(), sourceTable = UUID.randomUUID();
        database.getReplicaUrls().add(ReplicaLocation.builder().url(ORIGIN).replicaDatabaseId(sourceId).build());
        final var table = new Table();
        table.setId(UUID.randomUUID()); table.setDatabase(database);
        table.getReplicaUrls().add(ReplicaTableLocation.builder().url(ORIGIN).replicaTableId(sourceTable).build());
        database.getTables().add(table);
        when(databases.findForUpdateById(database.getId())).thenReturn(Optional.of(database));
        when(databases.save(database)).thenReturn(database);
        final UUID remoteDatabase = UUID.randomUUID(), remoteTable = UUID.randomUUID();
        final var dbUpdate = DatabaseUpdateReplicationUrlDto.builder().replicaUrl(TARGET).replicaDatabaseId(remoteDatabase).build();
        final var tableUpdate = TableUpdateReplicationUrlDto.builder().replicaUrl(TARGET).replicaTableId(remoteTable).build();
        when(purgeJobs.hasActiveInDatabase(database.getId())).thenReturn(true);
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> dbService.updateReplicationUrl(database.getId(), dbUpdate)).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> tableService.updateReplicationUrl(database.getId(), table.getId(), tableUpdate)).getStatusCode().value());
        assertEquals(1, database.getReplicaUrls().size());
        assertEquals(1, table.getReplicaUrls().size());
        verifyNoInteractions(search, cache, tableCache);
        when(purgeJobs.hasActiveInDatabase(database.getId())).thenReturn(false);
        dbService.updateReplicationUrl(database.getId(), dbUpdate);
        dbService.updateReplicationUrl(database.getId(), dbUpdate);
        tableService.updateReplicationUrl(database.getId(), table.getId(), tableUpdate);
        tableService.updateReplicationUrl(database.getId(), table.getId(), tableUpdate);
        assertEquals(2, database.getReplicaUrls().size());
        assertEquals(2, table.getReplicaUrls().size());
        assertThrows(MalformedException.class, () -> dbService.updateReplicationUrl(database.getId(),
                DatabaseUpdateReplicationUrlDto.builder().replicaUrl(ORIGIN).replicaDatabaseId(remoteDatabase).build()));
        assertThrows(MalformedException.class, () -> tableService.updateReplicationUrl(database.getId(), table.getId(),
                TableUpdateReplicationUrlDto.builder().replicaUrl(ORIGIN).replicaTableId(remoteTable).build()));
        assertEquals(sourceId, database.getReplicaUrls().getFirst().getReplicaDatabaseId());
        assertEquals(sourceTable, table.getReplicaUrls().getFirst().getReplicaTableId());
        assertEquals(remoteDatabase, database.getReplicaUrls().getLast().getReplicaDatabaseId());
        assertEquals(remoteTable, table.getReplicaUrls().getLast().getReplicaTableId());
        assertThrows(MalformedException.class, () -> dbService.updateReplicationUrl(database.getId(),
                DatabaseUpdateReplicationUrlDto.builder().replicaUrl("https://evil.example").replicaDatabaseId(UUID.randomUUID()).build()));
        assertThrows(MalformedException.class, () -> tableService.updateReplicationUrl(database.getId(), table.getId(),
                TableUpdateReplicationUrlDto.builder().replicaUrl("https://evil.example").replicaTableId(UUID.randomUUID()).build()));
        assertEquals(2, database.getReplicaUrls().size());
        assertEquals(2, table.getReplicaUrls().size());
        database.setCreationLocation(null); // The primary enrolls a site before accepting its first ID.
        database.getReplicaUrls().removeLast();
        table.getReplicaUrls().removeLast();
        assertThrows(MalformedException.class, () -> dbService.updateReplicationUrl(database.getId(), dbUpdate));
        assertThrows(MalformedException.class, () -> tableService.updateReplicationUrl(database.getId(), table.getId(), tableUpdate));
    }
}
