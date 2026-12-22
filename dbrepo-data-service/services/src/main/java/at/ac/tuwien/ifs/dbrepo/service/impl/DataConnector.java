package at.ac.tuwien.ifs.dbrepo.service.impl;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Container;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import com.mchange.v2.c3p0.ComboPooledDataSource;
import lombok.extern.slf4j.Slf4j;
import org.duckdb.DuckDBConnection;
import org.mariadb.jdbc.Configuration;
import org.mariadb.jdbc.Driver;
import org.mariadb.jdbc.HostAddress;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import at.ac.tuwien.ifs.dbrepo.service.ReplicationActivationService;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

@Slf4j
@Service
public abstract class DataConnector {

    @Autowired
    @Lazy
    private ReplicationActivationService inventoryLocks;

    // Data services share this database lock with irreversible schema changes. The separate
    // connection keeps it held across the implicit commits of MariaDB DDL and query routines.
    protected ReplicationActivationService.Mutation useInventory(
            Database database, UUID tableId, String name) throws SQLException {
        if (inventoryLocks == null) return null;
        final var guard = inventoryLocks.lockInventory(database, false);
        try {
            if (tableId != null || name != null) guard.requireAvailable(tableId, name);
            return guard;
        } catch (SQLException | RuntimeException e) {
            guard.close();
            throw e;
        }
    }

    protected static final int MAX_LOCK_ATTEMPTS = 3;

    protected static boolean isLockConflict(SQLException failure) {
        return failure.getErrorCode() == 1213 || failure.getErrorCode() == 1205;
    }

    protected static boolean rollback(Connection connection, Throwable failure) {
        try {
            connection.rollback();
            return true;
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
            return false;
        }
    }

    protected static void requireInnoDb(java.sql.Connection connection, String... tables) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?")) {
            for (String table : tables) {
                statement.setString(1, table);
                try (var result = statement.executeQuery()) {
                    if (!result.next() || !"InnoDB".equalsIgnoreCase(result.getString(1))) {
                        throw new SQLException("Atomic replication requires an InnoDB table: " + table);
                    }
                }
            }
        }
    }
    // Preserve existing connection behavior; deployments with TLS can select verify-full.
    @Value("${dbrepo.jdbc.ssl-mode:disable}")
    private String sslMode = "disable";

    // Activation locks need a dedicated connection. Keep metadata out of the JDBC URL and driver options.
    protected Connection openLockConnection(Container container, String databaseName) throws SQLException {
        final String host = container.getHost();
        final Integer port = container.getPort();
        if (host == null || !host.matches("[a-zA-Z0-9_.:-]+|\\[[a-fA-F0-9:.]+\\]")
                || port == null || port < 1 || port > 65535 || databaseName == null || databaseName.isBlank()
                || container.getImage() == null || !"mariadb".equals(container.getImage().getJdbcMethod())) {
            throw new SQLException("Invalid MariaDB activation endpoint");
        }
        // Connector/J 4 initializes the driver defaults (including nonMappedOptions) only when parsing.
        return Driver.connect(Configuration.parse("jdbc:mariadb://localhost/").toBuilder()
                .addresses(HostAddress.from(host, port))
                .database(databaseName)
                .user(container.getUsername())
                .password(container.getPassword())
                .sslMode(sslMode)
                .useServerPrepStmts(true)
                .build());
    }

    public ComboPooledDataSource getDataSource(Container container, String databaseName) {
        final ComboPooledDataSource dataSource = new ComboPooledDataSource();
        dataSource.setJdbcUrl(getJdbcUrl(container, databaseName));
        dataSource.setUser(container.getUsername());
        dataSource.setPassword(container.getPassword());
        dataSource.setInitialPoolSize(5);
        dataSource.setMinPoolSize(5);
        dataSource.setAcquireIncrement(5);
        dataSource.setMaxPoolSize(20);
        dataSource.setMaxStatements(100);
        return dataSource;
    }

    public ComboPooledDataSource getDataSource(Container container) {
        return getDataSource(container, null);
    }

    public ComboPooledDataSource getDataSource(Database database) {
        return getDataSource(database.getContainer(), database.getInternalName());
    }

    public String getSparkJdbcUrl(Container container, String databaseName) {
        final StringBuilder sb = new StringBuilder(getJdbcUrl(container, databaseName))
                .append("&sessionVariables=sql_mode='ANSI_QUOTES',time_zone='+00:00'");
        log.trace("mapped container to spark jdbc url: {}", sb);
        return sb.toString();
    }

    public String getSparkJdbcUrl(Database databaseDto) {
        return getSparkJdbcUrl(databaseDto.getContainer(), databaseDto.getInternalName());
    }

    public String getSparkS3Url(String bucket, String s3key) {
        final StringBuilder sb =  new StringBuilder("s3a://")
                .append(bucket)
                .append("/")
                .append(s3key);
        log.trace("mapped container to spark s3 url: {}", sb);
        return sb.toString();
    }

    public String getJdbcUrl(Container container, String databaseName) {
        final StringBuilder stringBuilder = new StringBuilder("jdbc:")
                .append(container.getImage().getJdbcMethod())
                .append("://")
                .append(container.getHost())
                .append(":")
                .append(container.getPort());
        if (databaseName != null) {
            stringBuilder.append("/")
                    .append(databaseName);
        }
        stringBuilder.append("?sslMode=")
                .append(java.net.URLEncoder.encode(sslMode, java.nio.charset.StandardCharsets.UTF_8))
                .append("&useServerPrepStmts=true");
        log.trace("mapped container to jdbc url: {}", stringBuilder);
        return stringBuilder.toString();
    }

    public final DuckDBConnection getDuckDbConnection() throws SQLException {
        return (DuckDBConnection) DriverManager.getConnection("jdbc:duckdb:");
    }

}
