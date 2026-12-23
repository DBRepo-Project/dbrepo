package at.ac.tuwien.ifs.dbrepo.service.impl;

import at.ac.tuwien.ifs.dbrepo.core.api.replication.TupleReplicationTimestampDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.service.ReplicationTimestampService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

@Slf4j
@Service
public class ReplicationTimestampServiceMariaDbImpl extends DataConnector implements ReplicationTimestampService {

    @Override
    public void saveTimestamps(Database database, List<TupleReplicationTimestampDto> timestamps) throws SQLException {
        writeBatch(database, timestamps, false, false);
    }

    @Override
    public void closeAndSaveTimestamps(Database database, List<TupleReplicationTimestampDto> timestamps)
            throws SQLException {
        writeBatch(database, timestamps, true, false);
    }

    @Override
    public void updateTimestampRowEnds(Database database, List<TupleReplicationTimestampDto> timestamps)
            throws SQLException {
        writeBatch(database, timestamps, false, true);
    }

    private void writeBatch(Database database, List<TupleReplicationTimestampDto> timestamps,
                            boolean closeEarlier, boolean requireRowEnd) throws SQLException {
        if (timestamps == null || timestamps.isEmpty()) {
            return;
        }
        for (TupleReplicationTimestampDto timestamp : timestamps) {
            if (timestamp == null || timestamp.getSiteUrl() == null || timestamp.getSiteUrl().isBlank()
                    || timestamp.getReplicationId() == null || timestamp.getReplicationId().isBlank()
                    || timestamp.getDatabaseId() == null || timestamp.getTableId() == null
                    || timestamp.getRowStart() == null || (requireRowEnd && timestamp.getRowEnd() == null)
                    || (timestamp.getRowEnd() != null && timestamp.getRowEnd().isBefore(timestamp.getRowStart()))) {
                throw new SQLException("Replication timestamp requires a complete source identity and valid period");
            }
            requireCanonicalOrigin(timestamp.getSiteUrl());
        }
        try (var guard = useInventory(database, null, null); var pool = getDataSource(database)) {
            if (guard != null) {
                for (var tableId : timestamps.stream().map(TupleReplicationTimestampDto::getTableId).distinct().toList()) {
                    guard.requireAvailable(tableId, null);
                }
            }
            for (int attempt = 1; ; attempt++) {
                try (Connection connection = pool.getConnection()) {
                    // MariaDB DDL commits implicitly, so finish schema preparation before the transaction.
                    ensureTableExists(connection);
                    try (PreparedStatement statement = connection.prepareStatement("SET SESSION time_zone = '+00:00'")) {
                        statement.executeUpdate();
                    }
                    connection.setAutoCommit(false);
                    try {
                        for (TupleReplicationTimestampDto timestamp : timestamps) {
                            if (closeEarlier) closeActiveTimestamp(connection, timestamp);
                            upsertTimestamp(connection, timestamp);
                        }
                        connection.commit();
                        return;
                    } catch (SQLException failure) {
                        final boolean rolledBack = rollback(connection, failure);
                        if (rolledBack && isLockConflict(failure) && attempt < MAX_LOCK_ATTEMPTS) continue;
                        throw failure;
                    } catch (RuntimeException failure) {
                        rollback(connection, failure);
                        throw failure;
                    }
                }
            }
        } catch (SQLException failure) {
            log.error("Failed to merge replication timestamps in database {}: {}", database.getInternalName(),
                    failure.getMessage());
            throw failure;
        }
    }

    public void ensureTableExists(Connection connection) throws SQLException {
        if (!connection.getAutoCommit()) {
            throw new SQLException("Timestamp schema initialization requires an auto-commit connection");
        }
        // Keep concurrent initializers on this server out of Galera DDL during a schema upgrade.
        try (var lock = connection.prepareStatement(
                "SELECT GET_LOCK(SHA2(CONCAT(DATABASE(), ':timestamp-schema'),256),10)");
             var row = lock.executeQuery()) {
            if (!row.next() || row.getInt(1) != 1) {
                throw new SQLException("Timed out locking timestamp schema initialization");
            }
        }
        try {
            initializeSchema(connection);
        } finally {
            try (var unlock = connection.prepareStatement(
                    "SELECT RELEASE_LOCK(SHA2(CONCAT(DATABASE(), ':timestamp-schema'),256))")) {
                unlock.execute();
            }
        }
    }

    private void initializeSchema(Connection connection) throws SQLException {
        final String statement = """
                CREATE TABLE IF NOT EXISTS tuple_replication_timestamps (
                    site_url       VARCHAR(512) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                    replication_id VARCHAR(255) NOT NULL,
                    database_id    VARCHAR(36)  NOT NULL,
                    table_id       VARCHAR(36)  NOT NULL,
                    row_start      TIMESTAMP(6) NOT NULL,
                    row_end        TIMESTAMP(6),
                    PRIMARY KEY (`site_url`, `replication_id`, `database_id`, `table_id`, `row_start`)
                ) ENGINE=InnoDB
                """;
        try (PreparedStatement preparedStatement = connection.prepareStatement(statement)) {
            preparedStatement.executeUpdate();
        }
        if (hasCurrentSchema(connection)) {
            ensureVersionColumns(connection);
            return;
        }
        // Keep legacy writers out between validation and the charset/key conversion.
        try (PreparedStatement lock = connection.prepareStatement(
                "LOCK TABLES tuple_replication_timestamps WRITE WAIT 10")) {
            lock.executeUpdate();
        }
        try {
            if (hasCurrentSchema(connection)) {
                ensureVersionColumns(connection);
                return;
            }
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT DISTINCT BINARY site_url AS site_url FROM tuple_replication_timestamps");
                 var result = query.executeQuery()) {
                while (result.next()) {
                    requireCanonicalOrigin(result.getString("site_url"));
                }
            }
            // One ALTER preserves surviving identities and timestamps; never normalize or truncate old origins.
            try (PreparedStatement alter = connection.prepareStatement("""
                    ALTER TABLE tuple_replication_timestamps
                        MODIFY site_url VARCHAR(512) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                        DROP PRIMARY KEY,
                        ADD PRIMARY KEY (`site_url`, `replication_id`, `database_id`, `table_id`, `row_start`)
                    """)) {
                alter.executeUpdate();
            }
            log.warn("Upgraded timestamp primary key in database {} preserving surviving rows. "
                    + "Prior source-identity collisions or overwritten row ends cannot be reconstructed; "
                    + "reconcile historical evidence against trusted sources or backups.", connection.getCatalog());
        } finally {
            try (PreparedStatement unlock = connection.prepareStatement("UNLOCK TABLES")) {
                unlock.executeUpdate();
            }
        }
        ensureVersionColumns(connection);
    }

    private void ensureVersionColumns(Connection connection) throws SQLException {
        try (var columns = connection.getMetaData().getColumns(connection.getCatalog(), null,
                "tuple_replication_timestamps", "master_site_ts")) {
            if (!columns.next()) {
                try (var ddl = connection.createStatement()) {
                    ddl.execute("ALTER TABLE tuple_replication_timestamps ADD COLUMN IF NOT EXISTS master_site_ts TIMESTAMP(6) NULL,"
                            + " ADD COLUMN IF NOT EXISTS visibility_start BIGINT, ADD COLUMN IF NOT EXISTS visibility_end BIGINT");
                }
            }
        }
        try (var index = connection.prepareStatement("SELECT 1 FROM information_schema.STATISTICS"
                + " WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='tuple_replication_timestamps'"
                + " AND INDEX_NAME='history_version' LIMIT 1"); var rows = index.executeQuery()) {
            if (!rows.next()) {
                try (var ddl = connection.prepareStatement("CREATE INDEX IF NOT EXISTS history_version"
                        + " ON tuple_replication_timestamps(table_id,replication_id,master_site_ts)")) {
                    ddl.executeUpdate();
                }
            }
        }
    }

    private boolean hasCurrentSchema(Connection connection) throws SQLException {
        final List<String> primaryKey = new ArrayList<>();
        boolean fullOriginColumn = false;
        try (PreparedStatement preparedStatement = connection.prepareStatement("""
                SELECT s.COLUMN_NAME, s.SUB_PART, t.ENGINE, c.COLUMN_TYPE, c.CHARACTER_SET_NAME, c.COLLATION_NAME
                FROM information_schema.STATISTICS s
                JOIN information_schema.TABLES t
                    ON t.TABLE_SCHEMA = s.TABLE_SCHEMA AND t.TABLE_NAME = s.TABLE_NAME
                JOIN information_schema.COLUMNS c
                    ON c.TABLE_SCHEMA = s.TABLE_SCHEMA AND c.TABLE_NAME = s.TABLE_NAME AND c.COLUMN_NAME = s.COLUMN_NAME
                WHERE s.TABLE_SCHEMA = DATABASE() AND s.TABLE_NAME = 'tuple_replication_timestamps'
                    AND s.INDEX_NAME = 'PRIMARY'
                ORDER BY s.SEQ_IN_INDEX
                """); var result = preparedStatement.executeQuery()) {
            while (result.next()) {
                if (!"InnoDB".equalsIgnoreCase(result.getString("ENGINE"))) {
                    throw new SQLException("Timestamp storage must use InnoDB; explicit migration required");
                }
                final String prefix = result.getString("SUB_PART");
                primaryKey.add(result.getString("COLUMN_NAME") + (prefix == null ? "" : ":" + prefix));
                if ("site_url".equals(result.getString("COLUMN_NAME"))) {
                    fullOriginColumn = "varchar(512)".equalsIgnoreCase(result.getString("COLUMN_TYPE"))
                            && "ascii".equals(result.getString("CHARACTER_SET_NAME"))
                            && "ascii_bin".equals(result.getString("COLLATION_NAME"));
                }
            }
        }
        if (primaryKey.equals(List.of("site_url", "replication_id", "database_id", "table_id", "row_start"))) {
            if (!fullOriginColumn) {
                throw new SQLException("Unrecognized timestamp origin column; preserve rows and migrate explicitly");
            }
            return true;
        }
        if (!primaryKey.equals(List.of("site_url:255", "replication_id", "row_start"))
                && !primaryKey.equals(List.of("site_url:255", "replication_id", "database_id", "table_id", "row_start"))) {
            throw new SQLException("Unrecognized timestamp primary key; preserve rows and migrate explicitly");
        }
        return false;
    }

    private void requireCanonicalOrigin(String site) throws SQLException {
        try {
            if (site == null || site.length() > 512 || site.chars().anyMatch(character -> character > 127)
                    || !site.equals(new ReplicationPeers(site).requireAllowedSite(site))) {
                throw new IllegalArgumentException();
            }
            final String host = URI.create(site).getHost();
            if (host.length() > 253 || List.of(host.split("\\.")).stream().anyMatch(label -> label.length() > 63)) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            // Do not log untrusted origins, which can contain credentials or other private data.
            throw new SQLException("Timestamp site_url must be a canonical ASCII replication origin (maximum 512 characters); "
                    + "invalid legacy origins require explicit reconciliation before migration");
        }
    }

    public static void upsertTimestamp(Connection connection, TupleReplicationTimestampDto timestamp) throws SQLException {
        if (connection.getAutoCommit()) throw new SQLException("Timestamp merge requires a transaction");
        java.time.Instant end = timestamp.getRowEnd();
        Long endSequence = timestamp.getVisibilityEnd();
        if ((timestamp.getVisibilityStart() != null && timestamp.getVisibilityStart() < 1)
                || (endSequence != null && (endSequence < 1 || end == null
                || (timestamp.getVisibilityStart() != null && endSequence <= timestamp.getVisibilityStart())))) {
            throw new SQLException("Invalid tuple visibility sequence");
        }
        // A late predecessor must end where an already delivered successor starts.
        try (var next = connection.prepareStatement("SELECT row_start,visibility_start FROM tuple_replication_timestamps"
                + " WHERE site_url=? AND replication_id=? AND database_id=? AND table_id=? AND row_start>? ORDER BY row_start LIMIT 1")) {
            next.setString(1, timestamp.getSiteUrl()); next.setString(2, timestamp.getReplicationId());
            next.setString(3, timestamp.getDatabaseId().toString()); next.setString(4, timestamp.getTableId().toString());
            next.setTimestamp(5, toTimestamp(timestamp), Calendar.getInstance(TimeZone.getTimeZone("UTC")));
            try (var r = next.executeQuery()) {
                if (r.next()) {
                    final java.time.Instant successor = r.getTimestamp(1, Calendar.getInstance(TimeZone.getTimeZone("UTC"))).toInstant();
                    if (end == null || successor.isBefore(end)) { end = successor; endSequence = (Long) r.getObject(2); }
                }
            }
        }
        final String statement = """
                INSERT INTO tuple_replication_timestamps
                    (site_url, replication_id, database_id, table_id, row_start, row_end,
                     master_site_ts, visibility_start, visibility_end)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    master_site_ts = COALESCE(master_site_ts, VALUES(master_site_ts)),
                    visibility_start = COALESCE(visibility_start, VALUES(visibility_start)),
                    visibility_end = CASE
                        WHEN row_end IS NULL OR VALUES(row_end) < row_end THEN VALUES(visibility_end)
                        WHEN VALUES(row_end) = row_end THEN COALESCE(visibility_end, VALUES(visibility_end))
                        ELSE visibility_end END,
                    row_end = CASE
                        WHEN row_end IS NULL THEN VALUES(row_end)
                        WHEN VALUES(row_end) IS NULL THEN row_end
                        ELSE LEAST(row_end, VALUES(row_end))
                    END
                """;
        try (PreparedStatement preparedStatement = connection.prepareStatement(statement)) {
            bindTimestamp(preparedStatement, timestamp);
            if (end == null) preparedStatement.setNull(6, Types.TIMESTAMP);
            else preparedStatement.setTimestamp(6, toTimestamp(end), Calendar.getInstance(TimeZone.getTimeZone("UTC")));
            if (timestamp.getMasterSiteTs() == null) preparedStatement.setNull(7, Types.TIMESTAMP);
            else preparedStatement.setTimestamp(7, Timestamp.from(TupleVersionHistory.requireMasterTimestamp(timestamp.getMasterSiteTs())), TupleVersionHistory.utc());
            preparedStatement.setObject(8, timestamp.getVisibilityStart());
            preparedStatement.setObject(9, endSequence);
            preparedStatement.executeUpdate();
        }
        try (var check = connection.prepareStatement("SELECT master_site_ts,visibility_start,row_end,visibility_end FROM tuple_replication_timestamps"
                + " WHERE site_url=? AND replication_id=? AND database_id=? AND table_id=? AND row_start=? FOR UPDATE")) {
            check.setString(1, timestamp.getSiteUrl());
            check.setString(2, timestamp.getReplicationId());
            check.setString(3, timestamp.getDatabaseId().toString());
            check.setString(4, timestamp.getTableId().toString());
            check.setTimestamp(5, toTimestamp(timestamp), Calendar.getInstance(TimeZone.getTimeZone("UTC")));
            try (var row = check.executeQuery()) {
                if (row.next()) {
                    if (row.getTimestamp(1, TupleVersionHistory.utc()) != null && timestamp.getMasterSiteTs() != null
                            && !row.getTimestamp(1, TupleVersionHistory.utc()).toInstant().equals(timestamp.getMasterSiteTs())) {
                        throw new SQLException("Timestamp interval belongs to a different tuple version");
                    }
                    if (row.getObject(2) != null && timestamp.getVisibilityStart() != null
                            && row.getLong(2) != timestamp.getVisibilityStart()) {
                        throw new SQLException("Timestamp interval has a conflicting visibility start");
                    }
                    final Timestamp previousEnd = row.getTimestamp(3, Calendar.getInstance(TimeZone.getTimeZone("UTC")));
                    if (previousEnd != null && previousEnd.toInstant().equals(end) && row.getObject(4) != null
                            && endSequence != null && row.getLong(4) != endSequence) {
                        throw new SQLException("Timestamp interval has a conflicting visibility end");
                    }
                }
            }
        }
    }

    private void closeActiveTimestamp(Connection connection, TupleReplicationTimestampDto timestamp)
            throws SQLException {
        final String statement = """
                UPDATE tuple_replication_timestamps
                SET row_end = ?, visibility_end = COALESCE(?, visibility_end)
                WHERE site_url = ?
                  AND replication_id = ?
                  AND database_id = ?
                  AND table_id = ?
                  AND row_start < ?
                  AND (row_end IS NULL OR row_end > ?)
                """;
        final Timestamp rowStart = toTimestamp(timestamp);
        final Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        try (PreparedStatement preparedStatement = connection.prepareStatement(statement)) {
            preparedStatement.setTimestamp(1, rowStart, utc);
            preparedStatement.setObject(2, timestamp.getVisibilityStart());
            preparedStatement.setString(3, timestamp.getSiteUrl());
            preparedStatement.setString(4, timestamp.getReplicationId());
            preparedStatement.setString(5, String.valueOf(timestamp.getDatabaseId()));
            preparedStatement.setString(6, String.valueOf(timestamp.getTableId()));
            preparedStatement.setTimestamp(7, rowStart, utc);
            preparedStatement.setTimestamp(8, rowStart, utc);
            preparedStatement.executeUpdate();
        }
    }

    private static void bindTimestamp(PreparedStatement preparedStatement, TupleReplicationTimestampDto timestamp)
            throws SQLException {
        preparedStatement.setString(1, timestamp.getSiteUrl());
        preparedStatement.setString(2, timestamp.getReplicationId());
        preparedStatement.setString(3, String.valueOf(timestamp.getDatabaseId()));
        preparedStatement.setString(4, String.valueOf(timestamp.getTableId()));
        final Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        preparedStatement.setTimestamp(5, toTimestamp(timestamp), utc);
        if (timestamp.getRowEnd() == null) {
            preparedStatement.setNull(6, Types.TIMESTAMP);
        } else {
            preparedStatement.setTimestamp(6, toTimestamp(timestamp.getRowEnd()), utc);
        }
    }

    private static Timestamp toTimestamp(TupleReplicationTimestampDto timestamp) {
        return toTimestamp(timestamp.getRowStart());
    }

    private static Timestamp toTimestamp(java.time.Instant value) {
        if (value == null) {
            return null;
        }
        final Timestamp timestamp = Timestamp.from(value);
        timestamp.setNanos((timestamp.getNanos() / 1000) * 1000);
        return timestamp;
    }
}
