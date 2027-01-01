package at.ac.tuwien.ifs.dbrepo.service.impl;

import at.ac.tuwien.ifs.dbrepo.service.DatabasePublicationService;
import at.ac.tuwien.ifs.dbrepo.cache.DatabaseCacheRepository;
import at.ac.tuwien.ifs.dbrepo.cache.TableCacheRepository;
import at.ac.tuwien.ifs.dbrepo.cache.ViewCacheRepository;
import at.ac.tuwien.ifs.dbrepo.config.RabbitConfig;
import at.ac.tuwien.ifs.dbrepo.core.api.database.CreateDatabaseDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.AccessTypeDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.DatabaseModifyVisibilityDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.DatabaseUpdateReplicationUrlDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.LocalDatabaseIdDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.ViewDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TableDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.ReplicationOwnerDto;
import at.ac.tuwien.ifs.dbrepo.core.api.user.UserDto;
import at.ac.tuwien.ifs.dbrepo.core.api.user.internal.UpdateUserPasswordDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.container.Container;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.*;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.Table;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.columns.TableColumn;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.constraints.foreignKey.ForeignKey;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.constraints.foreignKey.ForeignKeyReference;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.constraints.primaryKey.PrimaryKey;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.constraints.unique.Unique;
import at.ac.tuwien.ifs.dbrepo.core.exception.*;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationSites;
import at.ac.tuwien.ifs.dbrepo.core.mapper.MetadataMapper;
import at.ac.tuwien.ifs.dbrepo.gateway.DataServiceGateway;
import at.ac.tuwien.ifs.dbrepo.gateway.SearchServiceGateway;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.service.DatabaseService;
import at.ac.tuwien.ifs.dbrepo.service.PurgeBootstrapService;
import at.ac.tuwien.ifs.dbrepo.service.ReplicationService;
import at.ac.tuwien.ifs.dbrepo.service.ReplicaTopologyGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;

import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
public class DatabaseServiceImpl implements DatabaseService {

    private final RabbitConfig rabbitConfig;
    private final MetadataMapper metadataMapper;
    private final DatabaseRepository databaseRepository;
    private final DataServiceGateway dataServiceGateway;
    private final SearchServiceGateway searchServiceGateway;
    private final DatabaseCacheRepository databaseCacheRepository;

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private ReplicaTopologyGuard replicaTopology;

    @Autowired
    private PurgeBootstrapService purgeBootstrap;

    @Override
    @Transactional
    public void lockForUpdate(Database database) {
        entityManager.refresh(database, LockModeType.PESSIMISTIC_WRITE);
    }

    @Autowired
    private ReplicationService replicationService;

    @Autowired
    private at.ac.tuwien.ifs.dbrepo.service.SqlAccessSyncService sqlAccessSyncService;

    @Value("${dbrepo.baseUrl:http://localhost}")
    private String baseUrl;

    @Value("${dbrepo.replication.allowedSites:}")
    private String allowedSites;

    @Value("${dbrepo.replication.privateReplicas:false}")
    private boolean privateReplicas;

    @Autowired
    private TableCacheRepository tableCacheRepository;

    @Autowired
    private ViewCacheRepository viewCacheRepository;

    @Autowired
    public DatabaseServiceImpl(RabbitConfig rabbitConfig, MetadataMapper metadataMapper,
                               DatabaseRepository databaseRepository, DataServiceGateway dataServiceGateway,
                               SearchServiceGateway searchServiceGateway, DatabaseCacheRepository databaseCacheRepository) {
        this.rabbitConfig = rabbitConfig;
        this.metadataMapper = metadataMapper;
        this.databaseRepository = databaseRepository;
        this.dataServiceGateway = dataServiceGateway;
        this.searchServiceGateway = searchServiceGateway;
        this.databaseCacheRepository = databaseCacheRepository;
    }

    @Override
    public List<Database> findAll() {
        return databaseRepository.findAllDesc();
    }

    @Override
    public List<Database> findAllPublicOrSchemaPublic() {
        return databaseRepository.findAllPublicOrSchemaPublicDesc();
    }

    @Override
    public List<Database> findByInternalName(String internalName) {
        return databaseRepository.findAllByInternalNameDesc(internalName);
    }

    @Override
    public List<Database> findAllPublicOrSchemaPublicOrReadAccessByInternalName(String username, String internalName) {
        return databaseRepository.findAllPublicOrSchemaPublicOrReadAccessByInternalNameDesc(username, internalName);
    }

    @Override
    public List<Database> findAllPublicOrSchemaPublicOrReadAccess(String username) {
        return databaseRepository.findAllPublicOrSchemaPublicOrReadAccessDesc(username);
    }

    @Override
    public List<Database> findAllPublicOrSchemaPublicByInternalName(String internalName) {
        return databaseRepository.findAllPublicOrSchemaPublicByInternalNameDesc(internalName);
    }

    @Override
    @Transactional(readOnly = true)
    public Database findById(UUID id) throws DatabaseNotFoundException {
        final Optional<Database> database = databaseRepository.findById(id);
        if (database.isEmpty()) {
            log.error("Failed to find database with id {} in metadata database", id);
            throw new DatabaseNotFoundException("Failed to find database in metadata database");
        }
        return database.get();
    }

    @Override
    @Transactional
    public Database findForUpdateById(UUID id) throws DatabaseNotFoundException {
        return databaseRepository.findForUpdateById(id)
                .orElseThrow(() -> new DatabaseNotFoundException("Database not found"));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Database create(Container container, CreateDatabaseDto data, UserDto owner)
            throws DataServiceException, SearchServiceException, DataServiceConnectionException,
            DatabaseNotFoundException, SearchServiceConnectionException, DashboardServiceException,
            DashboardServiceConnectionException {
        return create(container, data, owner, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Database create(Container container, CreateDatabaseDto data, UserDto owner, UUID creationId)
            throws DataServiceException, SearchServiceException, DataServiceConnectionException,
            DatabaseNotFoundException, SearchServiceConnectionException, DashboardServiceException,
            DashboardServiceConnectionException {
        final UUID localId;
        if (creationId == null) {
            localId = null;
        } else {
            localId = replicationService.reserveCreation("DATABASE", container.getId(), data.getCreationLocation(),
                    creationId, null, data);
            final Database existing = replicationService.findCreated(Database.class, localId);
            if (existing != null) {
                return existing;
            }
        }
        final boolean draft = creationId == null;
        final boolean restrict = !draft && privateReplicas;
        final Database entity = Database.builder()
                .publicationState(draft ? PublicationState.DRAFT : PublicationState.LEGACY_REVIEW)
                .replicaPrivate(restrict)
                .id(localId)
                .isPublic(draft || restrict ? Boolean.FALSE : data.getIsPublic())
                .isSchemaPublic(draft || restrict ? Boolean.FALSE : data.getIsSchemaPublic())
                .isDashboardEnabled(false)
                .name(data.getName())
                .internalName(localId == null
                        ? metadataMapper.nameToInternalName(data.getName()) + metadataMapper.databaseSuffix()
                        : ReplicationCreation.databaseName(localId))
                .cid(data.getCid())
                .container(container)
                .ownedBy(owner.getUsername())
                .contactPerson(owner.getUsername())
                .tables(new LinkedList<>())
                .views(new LinkedList<>())
                .accesses(new LinkedList<>())
                .identifiers(new LinkedList<>())
                .replicaUrls(draft ? new LinkedList<>() : replicaLocations(data, creationId))
                .creationLocation(data.getCreationLocation() == null ? baseUrl : data.getCreationLocation())
                .build();
        /* create in data database */
        dataServiceGateway.createDatabase(at.ac.tuwien.ifs.dbrepo.core.api.database.internal.CreateDatabaseDto.builder()
                .purgeTombstones(creationId == null ? null : purgeBootstrap.fresh(entity, creationId))
                .containerId(data.getCid())
                .userId(owner.getId())
                .username(owner.getUsername())
                .password(owner.getAttributes().getMariadbPassword())
                .privilegedUsername(container.getPrivilegedUsername())
                .privilegedPassword(container.getPrivilegedPassword())
                .readonlyUsername(container.getReadonlyUsername())
                .readonlyPassword(container.getReadonlyPassword())
                .internalName(entity.getInternalName())
                .creationLocation(entity.getCreationLocation())
                .replicaUrls(metadataMapper.replicaLocationListToMap(entity.getReplicaUrls()))
                .build());
        entity.setExchangeName(rabbitConfig.getExchangeName());
        /* create in metadata database */
        final Database entity1 = databaseRepository.save(entity);
        entity1.getAccesses()
                .add(DatabaseAccess.builder()
                        .database(entity1)
                        .hdbid(entity1.getId())
                        .username(owner.getUsername())
                        .type(AccessType.WRITE_ALL)
                        .build());
        final Database database = databaseRepository.save(entity1);
        /* create in search service */
        searchServiceGateway.update(database);
        log.info("Created database with id {}", database.getId());
        return database;
    }

    private List<ReplicaLocation> replicaLocations(CreateDatabaseDto data, UUID creationId) {
        if (data.getReplicaUrls() == null) {
            return new LinkedList<>();
        }
        return data.getReplicaUrls()
                .stream()
                .map(url -> ReplicaLocation.builder()
                        .url(url)
                        .replicaDatabaseId(url.equals(data.getCreationLocation()) ? creationId : null)
                        .build())
                .collect(Collectors.toCollection(LinkedList::new));
    }

    @Override
    @Transactional(readOnly = true)
    public void updatePassword(Database database, UserDto user) throws DataServiceException, DataServiceConnectionException,
            DatabaseNotFoundException {
        final List<Database> databases = databaseRepository.findAllAtLestReadAccessDesc(user.getUsername())
                .stream()
                .distinct()
                .toList();
        log.debug("found {} distinct databases where access for user with id {} is present", databases.size(), user.getId());
        final UpdateUserPasswordDto payload = UpdateUserPasswordDto.builder()
                .username(user.getUsername())
                .password(user.getAttributes().getMariadbPassword())
                .build();
        dataServiceGateway.updateDatabase(database.getId(), payload);
        log.info("Updated user password in database with id {}", database.getId());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void restrictReplica(Database database) throws DatabaseNotFoundException, SearchServiceException,
            SearchServiceConnectionException {
        database.setReplicaPrivate(true);
        database.setIsPublic(false);
        database.setIsSchemaPublic(false);
        database.setIsDashboardEnabled(false);
        database.getTables().forEach(table -> {
            table.setIsPublic(false);
            table.setIsSchemaPublic(false);
        });
        database.getViews().forEach(view -> {
            view.setIsPublic(false);
            view.setIsSchemaPublic(false);
        });
        searchServiceGateway.update(databaseRepository.save(database));
        final var tableIds = database.getTables().stream().map(Table::getId).toList();
        final var viewIds = database.getViews().stream().map(View::getId).toList();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                databaseCacheRepository.deleteById(database.getId());
                tableCacheRepository.deleteAllById(tableIds);
                viewCacheRepository.deleteAllById(viewIds);
            }
        });
    }

    @Override
    @Transactional
    public Database modifyVisibility(Database database, DatabaseModifyVisibilityDto data)
            throws DatabaseNotFoundException, SearchServiceException, SearchServiceConnectionException {
        /* update in metadata database */
        DatabasePublicationService.requirePrivateDraft(database, data.getIsPublic(), data.getIsSchemaPublic());
        database.setIsPublic(data.getIsPublic());
        database.setIsSchemaPublic(data.getIsSchemaPublic());
        database.setIsDashboardEnabled(data.getIsDashboardEnabled());
        log.debug("visibility change affects {} table(s)", database.getTables().stream().filter(t -> !t.getIsSchemaPublic().equals(data.getIsSchemaPublic())).count());
        database.getTables()
                .forEach(table -> table.setIsSchemaPublic(data.getIsSchemaPublic()));
        database = databaseRepository.save(database);
        /* update the cache */
        databaseCacheRepository.deleteById(database.getId());
        /* update in open search service */
        searchServiceGateway.update(database);
        log.info("Updated database visibility of database with id {}", database.getId());
        return database;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Database modifyOwner(Database database, String username) throws DatabaseNotFoundException, SearchServiceException,
            SearchServiceConnectionException, DataServiceException, DataServiceConnectionException, AccessNotFoundException {
        final Optional<DatabaseAccess> existing = database.getAccesses().stream()
                .filter(access -> username.equals(access.getUsername())).findFirst();
        if (existing.isEmpty()) {
            database.getAccesses().add(DatabaseAccess.builder().database(database).hdbid(database.getId())
                    .username(username).type(AccessType.WRITE_ALL).sqlGrantPending(true).build());
        } else if (existing.get().getType() != AccessType.WRITE_ALL) {
            existing.get().setType(AccessType.WRITE_ALL);
            existing.get().setSqlGrantPending(true);
        }
        /* update in metadata database */
        database.setOwnedBy(username);
        database.setContactPerson(username);
        database = databaseRepository.save(database);
        /* update the cache */
        databaseCacheRepository.deleteById(database.getId());
        /* save in search service */
        searchServiceGateway.update(database);
        sqlAccessSyncService.afterCommit(database.getId());
        log.info("Updated database owner of database with id {}", database.getId());
        return database;
    }

    @Override
    @Transactional
    public Database modifyReplicationAccess(Database database, ReplicationOwnerDto owner,
                                            ReplicationAccessStatus status, String localUsername)
            throws DatabaseNotFoundException, SearchServiceException, SearchServiceConnectionException {
        if (owner != null) {
            database.setOriginOwnerSite(owner.getSiteUrl());
            database.setOriginOwnerIssuer(owner.getIssuer());
            database.setOriginOwnerSubject(owner.getSubject());
            database.setOriginOwnerUsername(owner.getUsername());
        }
        database.setReplicationAccessStatus(status);
        database.setReplicationLocalUsername(localUsername);
        if (status == ReplicationAccessStatus.MAPPED && localUsername != null) {
            database.setOwnedBy(localUsername);
            database.setContactPerson(localUsername);
        }
        database = databaseRepository.save(database);
        databaseCacheRepository.deleteById(database.getId());
        if (status == ReplicationAccessStatus.MAPPED) {
            searchServiceGateway.update(database);
        }
        return database;
    }

    @Override
    @Transactional
    public Database modifyImage(Database database, byte[] image) throws DatabaseNotFoundException,
            SearchServiceException, SearchServiceConnectionException {
        /* update in metadata database */
        database.setImage(image);
        database = databaseRepository.save(database);
        /* update the cache */
        databaseCacheRepository.deleteById(database.getId());
        /* save in search service */
        searchServiceGateway.update(database);
        log.info("Updated database owner of database with id {} & search database", database.getId());
        return database;
    }

    @Override
    @Transactional
    public Database modifyDashboard(Database database, String uid) throws DatabaseNotFoundException,
            SearchServiceException, SearchServiceConnectionException {
        /* update in metadata database */
        database.setDashboardUid(uid);
        database = databaseRepository.save(database);
        /* save in search service */
        searchServiceGateway.update(database);
        log.info("Updated database dashboard uid of database with id {} & search database", database.getId());
        return database;
    }

    @Override
    @Transactional(rollbackFor = {Exception.class})
    public Database updateTableMetadata(Database database) throws DatabaseNotFoundException, DataServiceException,
            SearchServiceException, SearchServiceConnectionException, DataServiceConnectionException,
            MalformedException, TableNotFoundException {
        for (TableDto table : dataServiceGateway.getTableSchemas(database.getId())) {
            if (database.getTables().stream().anyMatch(t -> t.getInternalName().equals(table.getInternalName()))) {
                log.debug("fetched known table from data service: {}.{}", database.getInternalName(), table.getInternalName());
                continue;
            }
            log.debug("fetched unknown table from data service: {}.{}", database.getInternalName(), table.getInternalName());
            final Table tableEntity = metadataMapper.tableDtoToTable(table);
            tableEntity.setIsPublic(database.getIsPublic());
            tableEntity.setIsSchemaPublic(database.getIsSchemaPublic());
            tableEntity.setDatabase(database);
            tableEntity.getColumns()
                    .forEach(column -> {
                        column.setTable(tableEntity);
                    });
            /* map unique constraint(s) */
            tableEntity.getConstraints()
                    .getUniques()
                    .forEach(uk -> {
                        uk.setTable(tableEntity);
                        uk.getColumns()
                                .forEach(column -> {
                                    column.setTable(tableEntity);
                                });
                        log.trace("mapped unique constraint: {} ({})", tableEntity.getName(), uk.getColumns().stream().map(TableColumn::getInternalName).toList());
                    });
            /* map foreign key constraint(s) */
            tableEntity.getConstraints()
                    .getForeignKeys()
                    .forEach(fk -> {
                        fk.setTable(tableEntity);
                        log.trace("mapped foreign key constraint: {} ({}) -> {} ({})", fk.getTable().getInternalName(), fk.getReferences().stream().map(r -> r.getColumn().getInternalName()).toList(), fk.getReferencedTable().getInternalName(), fk.getReferences().stream().map(r -> r.getReferencedColumn().getInternalName()).toList());
                    });
            /* map primary key constraint */
            for (PrimaryKey key : tableEntity.getConstraints().getPrimaryKey()) {
                final Optional<TableColumn> optional = tableEntity.getColumns()
                        .stream()
                        .filter(c -> c.getInternalName().equals(key.getColumn().getInternalName()))
                        .findFirst();
                if (optional.isEmpty()) {
                    log.error("Failed to find primary key column {} in table {}.{}", key.getColumn().getInternalName(), database.getInternalName(), table.getInternalName());
                    throw new MalformedException("Failed to find primary key column: " + key.getColumn().getInternalName());
                }
                key.setTable(tableEntity);
                key.setColumn(optional.get());
            }
            database.getTables()
                    .add(tableEntity);
        }
        /* update referenced tables after they are known to the service */
        for (ForeignKey foreignKey : database.getTables().stream().map(t -> t.getConstraints().getForeignKeys()).flatMap(List::stream).toList()) {
            final Optional<Table> optional = database.getTables()
                    .stream()
                    .filter(t -> t.getInternalName().equals(foreignKey.getReferencedTable().getInternalName()))
                    .findFirst();
            if (optional.isEmpty()) {
                log.error("Failed to find referenced table: {}.{}", database.getInternalName(), foreignKey.getReferencedTable().getInternalName());
                throw new IllegalArgumentException("Failed to find referenced table: " + database.getInternalName() + "." + foreignKey.getReferencedTable().getInternalName());
            }
            foreignKey.setReferencedTable(optional.get());
            for (ForeignKeyReference reference : foreignKey.getReferences()) {
                reference.setForeignKey(foreignKey);
                final Optional<TableColumn> optional1 = database.getTables()
                        .stream()
                        .filter(t -> t.getInternalName().equals(foreignKey.getTable().getInternalName()))
                        .map(Table::getColumns)
                        .flatMap(List::stream)
                        .filter(c -> c.getInternalName().equals(reference.getColumn().getInternalName()))
                        .findFirst();
                if (optional1.isEmpty()) {
                    log.error("Failed to find foreign key column: {}.{}.{}", database.getInternalName(), foreignKey.getTable().getInternalName(), reference.getColumn().getInternalName());
                    throw new IllegalArgumentException("Failed to find foreign key column: " + reference.getColumn().getInternalName());
                }
                reference.setColumn(optional1.get());
                final Optional<TableColumn> optional2 = database.getTables()
                        .stream()
                        .filter(t -> t.getInternalName().equals(foreignKey.getReferencedTable().getInternalName()))
                        .map(Table::getColumns)
                        .flatMap(List::stream)
                        .filter(c -> c.getInternalName().equals(reference.getReferencedColumn().getInternalName()))
                        .findFirst();
                if (optional2.isEmpty()) {
                    log.error("Failed to find foreign key referenced column: {}", reference.getReferencedColumn().getInternalName());
                    throw new IllegalArgumentException("Failed to find foreign key referenced column: " + reference.getReferencedColumn().getInternalName());
                }
                reference.setReferencedColumn(optional2.get());
            }
        }
        /* correct the unique constraint columns */
        for (Table table : database.getTables()) {
            for (Unique uniqueConstraint : table.getConstraints().getUniques()) {
                uniqueConstraint.setColumns(new LinkedList<>(uniqueConstraint.getColumns()
                        .stream()
                        .map(column -> {
                            final Optional<TableColumn> optional = table.getColumns()
                                    .stream()
                                    .filter(c -> c.getInternalName().equals(column.getInternalName()))
                                    .findFirst();
                            if (optional.isEmpty()) {
                                log.error("Failed to find unique constraint column: {}", column.getInternalName());
                                throw new IllegalArgumentException("Failed to find unique constraint column: " + column.getInternalName());
                            }
                            return optional.get();
                        })
                        .toList()));
            }
        }
        /* update in metadata database */
        database = databaseRepository.save(database);
        /* save in search service */
        searchServiceGateway.update(database);
        log.info("Updated table metadata of database with id {} & search database", database.getId());
        return database;
    }

    @Override
    @Transactional(rollbackFor = {Exception.class})
    public Database updateViewMetadata(Database database) throws DatabaseNotFoundException, DataServiceException,
            SearchServiceException, SearchServiceConnectionException, DataServiceConnectionException,
            ViewNotFoundException {
        for (ViewDto view : dataServiceGateway.getViewSchemas(database.getId())) {
            if (database.getViews().stream().anyMatch(v -> v.getInternalName().equals(view.getInternalName()))) {
                log.debug("fetched known view from data service: {}.{}", database.getInternalName(), view.getInternalName());
                continue;
            }
            log.debug("fetched unknown view from data service: {}.{}", database.getInternalName(), view.getInternalName());
            final View viewEntity = metadataMapper.viewDtoToView(view);
            viewEntity.setDatabase(database);
            for (ViewColumn column : viewEntity.getColumns()) {
                column.setView(viewEntity);
            }
            database.getViews()
                    .add(viewEntity);
        }
        /* update in metadata database */
        database = databaseRepository.save(database);
        /* save in search service */
        searchServiceGateway.update(database);
        log.info("Updated view metadata of database with id {} & search database", database.getId());
        return database;
    }

    @Override
    @Transactional
    public Database updateReplicationUrl(UUID databaseId, DatabaseUpdateReplicationUrlDto data)
            throws DatabaseNotFoundException, SearchServiceException, SearchServiceConnectionException,
            MalformedException {
        final Database database = replicaTopology.lock(databaseId);
        final String site;
        try {
            site = new ReplicationPeers(allowedSites).requireAllowedSite(data.getReplicaUrl());
        } catch (IllegalArgumentException e) {
            throw new MalformedException("Untrusted replica URL", e);
        }
        final Optional<ReplicaLocation> replicaLocation = database.getReplicaUrls()
                .stream()
                .filter(location -> location.getUrl().equals(site))
                .findFirst();
        final ReplicaLocation location;
        if (replicaLocation.isPresent()) {
            location = replicaLocation.get();
            if (location.getReplicaDatabaseId() != null && !location.getReplicaDatabaseId().equals(data.getReplicaDatabaseId())) {
                throw new MalformedException("Cannot replace an established replica database identity");
            }
        } else {
            if (!ReplicationSites.isReplica(database.getCreationLocation(), baseUrl)) {
                throw new MalformedException("Replica site must be registered on the primary before mapping its identity");
            }
            location = ReplicaLocation.builder().url(site).build();
            database.getReplicaUrls().add(location);
        }
        location.setReplicaDatabaseId(data.getReplicaDatabaseId());
        final Database updatedDatabase = databaseRepository.save(database);
        databaseCacheRepository.deleteById(updatedDatabase.getId());
        searchServiceGateway.update(updatedDatabase);
        log.info("Updated replica database id for database {}", updatedDatabase.getId());
        return updatedDatabase;
    }

    @Override
    @Transactional(readOnly = true)
    public LocalDatabaseIdDto findLocalDatabaseIdByReplicaDatabaseId(UUID replicaDatabaseId)
            throws DatabaseNotFoundException {
        final Optional<Database> database = databaseRepository.findByReplicaDatabaseId(replicaDatabaseId);
        if (database.isEmpty()) {
            log.error("Failed to find database with replica database id {}", replicaDatabaseId);
            throw new DatabaseNotFoundException("Failed to find database with replica database id " + replicaDatabaseId);
        }
        return new LocalDatabaseIdDto(database.get().getId(), replicaDatabaseId);
    }

}
