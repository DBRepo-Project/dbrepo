package at.ac.tuwien.ifs.dbrepo.service.impl;

import at.ac.tuwien.ifs.dbrepo.core.api.database.internal.CreateDatabaseDto;
import at.ac.tuwien.ifs.dbrepo.core.api.user.internal.UpdateUserPasswordDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Container;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.exception.DatabaseMalformedException;
import at.ac.tuwien.ifs.dbrepo.core.exception.QueryStoreCreateException;
import at.ac.tuwien.ifs.dbrepo.core.i18n.Constants;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicationCreation;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationSites;
import at.ac.tuwien.ifs.dbrepo.mapper.MariaDbMapper;
import at.ac.tuwien.ifs.dbrepo.service.DatabaseService;
import com.mchange.v2.c3p0.ComboPooledDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.SQLException;

@Slf4j
@Service
public class DatabaseServiceMariaDbImpl extends DataConnector implements DatabaseService {

    private final MariaDbMapper mariaDbMapper;

    @Value("${dbrepo.baseUrl:http://localhost}")
    private String baseUrl;

    @Autowired
    public DatabaseServiceMariaDbImpl(MariaDbMapper mariaDbMapper) {
        this.mariaDbMapper = mariaDbMapper;
    }

    @Override
    public Database create(Container container, CreateDatabaseDto data) throws DatabaseMalformedException,
            SQLException {
        if (TablePurgeService.isPrivateSchema(data.getInternalName())) {
            throw new DatabaseMalformedException("Database name is reserved for internal purge receipts");
        }
        Database db = Database.builder().internalName(data.getInternalName()).container(container)
                .creationLocation(data.getCreationLocation()).replicaUrls(data.getReplicaUrls()).build();
        try (ComboPooledDataSource dataSource = getDataSource(container);
             Connection connection = dataSource.getConnection()) {
            try {
                /* create database if not exists */
                final long start = System.currentTimeMillis();
                if (ReplicationSites.isReplica(data.getCreationLocation(), baseUrl)) {
                    final var creationId = data.getReplicaUrls() == null ? null
                            : data.getReplicaUrls().get(data.getCreationLocation());
                    final var legacyId = ReplicationCreation.localId("DATABASE", data.getContainerId(),
                            data.getCreationLocation(), creationId);
                    final var targetId = ReplicationCreation.localId("DATABASE", data.getContainerId(),
                            data.getCreationLocation(), creationId, baseUrl);
                    // Metadata retains legacy reservations and scopes new reservations to this target site.
                    final var id = ReplicationCreation.databaseName(legacyId).equals(data.getInternalName())
                            ? legacyId : targetId;
                    final String schema = ReplicationCreation.databaseName(id);
                    if (!schema.equals(data.getInternalName())) {
                        throw new SQLException("Replicated database name does not match its creation identity");
                    }
                    db.setId(id);
                    ReplicaDdl.createDatabase(connection, schema, id.toString(), () -> {
                        if (data.getPurgeTombstones() == null || data.getPurgeTombstones().isEmpty()) return;
                        connection.setCatalog(schema);
                        for (var entry : data.getPurgeTombstones()) {
                            if (entry == null || !id.equals(entry.targetDatabaseId()) || !creationId.equals(entry.sourceDatabaseId()))
                                throw new SQLException("Bootstrap tombstone database binding conflict");
                            TablePurgeService.installBootstrap(connection, db, entry.sourceTableId(),
                                    entry.operationId(), entry.internalName(), entry.affectedSubsets());
                        }
                        connection.commit();
                    });
                } else {
                    if (data.getPurgeTombstones() != null && !data.getPurgeTombstones().isEmpty())
                        throw new SQLException("Bootstrap tombstones require a replicated database creation identity");
                    try (var statement = connection.prepareStatement(
                            mariaDbMapper.databaseCreateDatabaseQuery(data.getInternalName()))) {
                        statement.execute();
                    }
                }
                connection.commit();
                log.atDebug()
                        .setMessage("created database: " + data.getInternalName())
                        .addKeyValue(Constants.DURATION, System.currentTimeMillis() - start)
                        .addKeyValue(Constants.ACTION, "create_database")
                        .log();
            } catch (SQLException e) {
                connection.rollback();
                if (e.getSQLState() != null && e.getSQLState().startsWith("08")) {
                    throw e;
                }
                log.error("Failed to create database access: {}", e.getMessage());
                throw new DatabaseMalformedException("Failed to create database access: " + e.getMessage(), e);
            }
        }
        log.info("Created database with name {}", data.getInternalName());
        return db;
    }

    @Override
    public void createQueryStore(Container container, String databaseName) throws SQLException,
            QueryStoreCreateException {
        final ComboPooledDataSource dataSource = getDataSource(container, databaseName);
        final Connection connection = dataSource.getConnection();
        try {
            /* create query store */
            final boolean resumable = ReplicaDdl.isReplicaDatabase(connection, databaseName);
            long start = System.currentTimeMillis();
            ReplicaDdl.initialize(connection, mariaDbMapper.queryStoreCreateTableRawQuery(), resumable);
            ReplicaDdl.initializeMetadataLock(connection, mariaDbMapper.queryStoreCreateMetadataLockRawQuery(), resumable);
            log.atDebug()
                    .setMessage("created query store in database: " + databaseName)
                    .addKeyValue(Constants.DURATION, System.currentTimeMillis() - start)
                    .addKeyValue(Constants.ACTION, "create_query_store")
                    .log();
            start = System.currentTimeMillis();
            ReplicaDdl.initialize(connection, mariaDbMapper.queryStoreCreateHashTableProcedureRawQuery(), resumable);
            log.atDebug()
                    .setMessage("created query store hash table procedure in database: " + databaseName)
                    .addKeyValue(Constants.DURATION, System.currentTimeMillis() - start)
                    .addKeyValue(Constants.ACTION, "create_procedure_hash_table")
                    .log();
            start = System.currentTimeMillis();
            ReplicaDdl.initialize(connection, mariaDbMapper.queryStoreCreateStoreQueryProcedureRawQuery(), resumable);
            log.atDebug()
                    .setMessage("created query store procedure in database: " + databaseName)
                    .addKeyValue(Constants.DURATION, System.currentTimeMillis() - start)
                    .addKeyValue(Constants.ACTION, "create_procedure_store_query")
                    .log();
            start = System.currentTimeMillis();
            ReplicaDdl.initialize(connection, mariaDbMapper.queryStoreCreateInternalStoreQueryProcedureRawQuery(), resumable);
            log.atDebug()
                    .setMessage("created internal query store procedure in database: " + databaseName)
                    .addKeyValue(Constants.DURATION, System.currentTimeMillis() - start)
                    .addKeyValue(Constants.ACTION, "create_procedure_internal_store_query")
                    .log();
            start = System.currentTimeMillis();
            ReplicaDdl.initialize(connection, mariaDbMapper.queryStoreCreateInternalHashQueryProcedureRawQuery(), resumable);
            log.atDebug()
                    .setMessage("created query hash procedure in database: " + databaseName)
                    .addKeyValue(Constants.DURATION, System.currentTimeMillis() - start)
                    .addKeyValue(Constants.ACTION, "create_procedure_hash_query")
                    .log();
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            log.error("Failed to create query store: {}", e.getMessage());
            throw new QueryStoreCreateException("Failed to create query store: " + e.getMessage(), e);
        } finally {
            dataSource.close();
        }
        log.info("Created query store in database with name {}", databaseName);
    }

    @Override
    public void update(Database database, UpdateUserPasswordDto data) throws SQLException,
            DatabaseMalformedException {
        final ComboPooledDataSource dataSource = getDataSource(database);
        final Connection connection = dataSource.getConnection();
        try {
            /* update user password */
            final long start = System.currentTimeMillis();
            connection.prepareStatement(mariaDbMapper.databaseSetPasswordQuery(data.getUsername(), data.getPassword()))
                    .execute();
            log.atDebug()
                    .setMessage("updated user password: " + database.getInternalName())
                    .addKeyValue(Constants.DURATION, System.currentTimeMillis() - start)
                    .addKeyValue(Constants.ACTION, "update_user_password")
                    .log();
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            log.error("Failed to update user password (SQLState={}, code={})", e.getSQLState(), e.getErrorCode());
            throw new DatabaseMalformedException("Failed to update user password (SQLState=" + e.getSQLState()
                    + ", code=" + e.getErrorCode() + ")");
        } finally {
            dataSource.close();
        }
        log.info("Updated user password in database with id {}", database.getId());
    }
}
