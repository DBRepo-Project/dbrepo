package at.ac.tuwien.ifs.dbrepo.service.impl;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationSites;
import at.ac.tuwien.ifs.dbrepo.service.ReplicationActivationService;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

@Service
public class TablePurgeService extends DataConnector {
    private static final String PRIVATE_SCHEMA = "dbrepo_purge_internal";
    private static final String RECEIPTS = PRIVATE_SCHEMA + ".table_receipts";
    private final ReplicationActivationService activation;
    private final RestTemplate metadata;
    private final String localSite;

    public TablePurgeService(ReplicationActivationService activation,
                             @Qualifier("metadataServiceRestTemplate") RestTemplate metadata,
                             @Value("${dbrepo.baseUrl}") String localSite) {
        this.activation = activation;
        this.metadata = metadata;
        this.localSite = new ReplicationPeers(localSite).requireAllowedSite(localSite);
    }

    public record Authorization(@JsonProperty("operation_id") UUID operationId, boolean committed,
                                @JsonProperty("affected_subsets") List<UUID> affectedSubsets,
                                @JsonProperty("physical_id") Long physicalId) { }
    public record SubsetInventory(int version, @JsonProperty("databaseId") UUID databaseId,
                                  @JsonProperty("tableId") UUID tableId, Set<UUID> affected,
                                  Set<UUID> unresolved, Set<UUID> unrelated) { }
    public record PhysicalInventory(int version, @JsonProperty("databaseId") UUID databaseId,
                                    @JsonProperty("tableId") UUID tableId, @JsonProperty("physicalId") long physicalId,
                                    List<String> blockers) { }
    private record Receipt(UUID operation, String name, long physicalId, boolean complete) { }

    public PhysicalInventory blockers(Database db, Table table) throws SQLException {
        try (var pool = getDataSource(db); var c = pool.getConnection()) {
            Receipt saved = receipt(c, db, table);
            long physical = saved == null ? generation(c, table.getInternalName()) : saved.physicalId();
            return new PhysicalInventory(1, db.getId(), table.getId(), physical,
                    blockers(c, db, table, saved, subsets(c, db, table)));
        }
    }

    public void purge(Database db, Table table, UUID operation) throws SQLException {
        // Keep the exclusive lock on its own connection across implicit commits of MariaDB DDL.
        try (var guard = activation.lockInventory(db, true);
             var pool = getDataSource(db); var c = pool.getConnection()) {
            var authorization = metadata.getForObject("/api/v1/database/{db}/table/{table}/purge-authorization",
                    Authorization.class, db.getId(), table.getId());
            if (authorization == null || !authorization.committed() || !operation.equals(authorization.operationId())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No committed authorization for this operation");
            }
            c.setAutoCommit(true);
            Receipt saved = receipt(c, db, table);
            if (saved != null && (!saved.operation().equals(operation) || !saved.name().equals(table.getInternalName()))) {
                throw conflict("purge_receipt_identity_conflict");
            }
            if (saved != null && saved.complete()) return;
            final var inventory = subsets(c, db, table);
            final List<String> blockers = blockers(c, db, table, saved, inventory);
            long physical = saved == null ? generation(c, table.getInternalName()) : saved.physicalId();
            if (physical < 0 || authorization.physicalId() == null || authorization.physicalId() != physical) {
                blockers.add("authorized_physical_generation_changed");
            }
            if (authorization.affectedSubsets() == null ||
                    !new HashSet<>(authorization.affectedSubsets()).equals(inventory.affected())) {
                blockers.add("affected_subsets_changed");
            }
            if (!blockers.isEmpty()) {
                if (saved != null) throw new SQLException("Reserved purge requires reconciliation: " + blockers);
                throw conflict(String.join(", ", blockers));
            }
            if (saved == null) {
                prepareReceipts(c);
                try (var insert = c.prepareStatement("INSERT INTO " + RECEIPTS +
                        " (database_id,table_id,operation_id,internal_name,physical_id,affected_subsets,schema_name) VALUES (?,?,?,?,?,?,DATABASE())")) {
                    insert.setString(1, db.getId().toString());
                    insert.setString(2, table.getId().toString());
                    insert.setString(3, operation.toString());
                    insert.setString(4, table.getInternalName());
                    insert.setLong(5, physical);
                    insert.setString(6, inventory.affected().stream().map(id -> "\"" + id + "\"")
                            .collect(java.util.stream.Collectors.joining(",", "[", "]")));
                    insert.executeUpdate();
                }
                saved = new Receipt(operation, table.getInternalName(), physical, false);
            }
            if (exists(c, saved.name())) {
                // Refuse to drop a replacement, including an out-of-band DBA restore between attempts.
                String target = TupleVersionHistory.quote(saved.name());
                try (var ddl = c.createStatement()) {
                    ddl.execute("LOCK TABLES " + target + " WRITE");
                    try {
                        if (generation(c, saved.name()) != saved.physicalId()) {
                            throw new SQLException("Physical table generation differs from the reserved operation");
                        }
                        ddl.execute("DROP TABLE " + target);
                    } finally {
                        ddl.execute("UNLOCK TABLES");
                    }
                }
            }
            try (var finish = c.prepareStatement("UPDATE " + RECEIPTS + " SET complete=TRUE WHERE operation_id=?")) {
                finish.setString(1, operation.toString());
                if (finish.executeUpdate() != 1) throw new SQLException("Missing purge completion receipt");
            }
        }
    }

    private List<String> blockers(Connection c, Database db, Table table, Receipt saved, SubsetInventory inventory) throws SQLException {
        List<String> reasons = new ArrayList<>();
        if (!db.getId().equals(table.getDatabaseId()) || table.getArchivedAt() == null
                || db.getTables() == null || db.getTables().stream().noneMatch(entry ->
                table.getId().equals(entry.getId()) && table.getInternalName().equals(entry.getInternalName())
                        && table.getArchivedAt().equals(entry.getArchivedAt()))) {
            reasons.add("archive_identity");
        }
        if (ReplicationSites.isReplica(db.getCreationLocation(), localSite)
                || ReplicationSites.isReplica(table.getCreationLocation(), localSite)
                || db.getReplicaUrls() != null && !db.getReplicaUrls().isEmpty()
                || table.getReplicaUrls() != null && !table.getReplicaUrls().isEmpty()) reasons.add("replicated_table");
        String name = table.getInternalName();
        if (isPrivateSchema(db.getInternalName()) || name == null || !name.matches("[a-zA-Z0-9_]{1,64}") || !db.getInternalName().matches("[a-zA-Z0-9_]{1,64}")
                || name.matches("(?i)(qs_|dbrepo_|_dbrepo_|tuple_replication_|replication_).*")) {
            reasons.add("unverified_physical_name");
            return reasons;
        }
        if (privateSchemaExists(c) && (!hasReceipts(c) || any(c, "SELECT 1 FROM information_schema.TABLES"
                + " WHERE TABLE_SCHEMA=? AND TABLE_NAME<>'table_receipts'", PRIVATE_SCHEMA))) {
            reasons.add("private_schema_name_collision");
        }
        if (saved != null && !exists(c, name)) return reasons;
        if (!any(c, "SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND BINARY TABLE_NAME=?"
                + " AND TABLE_TYPE='SYSTEM VERSIONED' AND ENGINE='InnoDB'", name) || generation(c, name) < 0) {
            reasons.add("unverified_system_versioned_table");
        }
        if (saved != null && saved.physicalId() != generation(c, name)) reasons.add("physical_generation_changed");
        if (any(c, "SHOW GLOBAL VARIABLES WHERE Variable_name='wsrep_on' AND Value='ON'")) reasons.add("clustered_data_database");
        if (!inventory.unresolved().isEmpty()) reasons.add("subset_inventory");
        if (any(c, "SELECT 1 FROM information_schema.SCHEMA_PRIVILEGES WHERE"
                + " (DATABASE() LIKE TABLE_SCHEMA OR ? LIKE TABLE_SCHEMA) AND PRIVILEGE_TYPE NOT IN ('SELECT','SHOW VIEW','USAGE')"
                + " AND REPLACE(GRANTEE,CHAR(39),'')<>CURRENT_USER() LIMIT 1", PRIVATE_SCHEMA)
                || any(c, "SELECT 1 FROM information_schema.TABLE_PRIVILEGES WHERE TABLE_SCHEMA IN (DATABASE(),?)"
                        + " AND PRIVILEGE_TYPE NOT IN ('SELECT','SHOW VIEW') AND REPLACE(GRANTEE,CHAR(39),'')<>CURRENT_USER() LIMIT 1", PRIVATE_SCHEMA)) {
            reasons.add("direct_sql_writer_grants");
        }
        if (any(c, "SELECT 1 FROM information_schema.VIEWS WHERE TABLE_SCHEMA=DATABASE() OR"
                + " (TABLE_SCHEMA NOT IN ('sys','mysql','information_schema','performance_schema')"
                + " AND (VIEW_DEFINITION IS NULL OR LOCATE(CONCAT(CHAR(96),DATABASE(),CHAR(96)),VIEW_DEFINITION)>0)) LIMIT 1")) reasons.add("view_inventory");
        if (any(c, "SELECT 1 FROM information_schema.KEY_COLUMN_USAGE WHERE REFERENCED_TABLE_SCHEMA=DATABASE()"
                + " AND REFERENCED_TABLE_NAME=? AND NOT (TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?) LIMIT 1", name, name)) reasons.add("incoming_foreign_key");
        if (any(c, "SELECT 1 FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=DATABASE() LIMIT 1")
                || any(c, "SELECT 1 FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA=DATABASE() AND ROUTINE_TYPE='FUNCTION' LIMIT 1")) {
            reasons.add("unresolved_trigger_or_function_dependencies");
        }
        if (exists(c, "replication_activation") && any(c, "SELECT 1 FROM replication_activation WHERE enabled=TRUE")
                || any(c, "SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?"
                        + " AND COLUMN_NAME='replication_key'", name)) reasons.add("replication_history");
        for (String shared : List.of("tuple_replication_notification_outbox", "tuple_replication_inbox",
                "tuple_replication_versions", "tuple_replication_timestamps", "tuple_replication_heads",
                "tuple_replication_table_heads", "replication_history_snapshots")) {
            if (exists(c, shared) && any(c, "SELECT 1 FROM " + shared + " WHERE table_id=? LIMIT 1", table.getId().toString())) {
                reasons.add(shared);
            }
        }
        if (exists(c, TupleVersionHistory.importedName(table)) || any(c, "SELECT 1 FROM information_schema.TABLES"
                + " WHERE TABLE_SCHEMA=DATABASE() AND (LEFT(TABLE_NAME,15)='_dbrepo_domain_' AND"
                + " SUBSTRING(TABLE_NAME,16,32)=? OR LEFT(TABLE_NAME,13)='_dbrepo_hash_' OR LEFT(TABLE_NAME,14)='_dbrepo_query_') LIMIT 1",
                table.getId().toString().replace("-", ""))) reasons.add("retained_history_or_query_worktable");
        if (exists(c, "qs_subset_results") || exists(c, "qs_subset_result_rows")) reasons.add("legacy_subset_results");
        if (exists(c, "dbrepo_replication_ddl") && any(c, "SELECT 1 FROM dbrepo_replication_ddl WHERE object_name IN ('',?)", name)) {
            reasons.add("replica_creation_receipt");
        }
        return reasons;
    }

    public SubsetInventory subsets(Database db, Table table) throws SQLException {
        try (var pool = getDataSource(db); var c = pool.getConnection()) {
            return subsets(c, db, table);
        }
    }

    private SubsetInventory subsets(Connection c, Database db, Table table) throws SQLException {
        var affected = new TreeSet<UUID>();
        var unknown = new TreeSet<UUID>();
        var unrelated = new TreeSet<UUID>();
        if (!any(c, "SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()"
                + " AND TABLE_NAME='qs_queries' AND COLUMN_NAME='execution_context'")) {
            try (var q = c.prepareStatement("SELECT DISTINCT id FROM qs_queries FOR SYSTEM_TIME ALL");
                 var rows = q.executeQuery()) {
                while (rows.next()) unknown.add(UUID.fromString(rows.getString(1)));
            }
            return new SubsetInventory(1, db.getId(), table.getId(), affected, unknown, unrelated);
        }
        // Include old persistence revisions and retired rows. A single ambiguous version blocks that ID.
        try (var q = c.prepareStatement("SELECT id,creation_location,query,execution_context FROM qs_queries FOR SYSTEM_TIME ALL");
             var rows = q.executeQuery()) {
            while (rows.next()) {
                UUID id = UUID.fromString(rows.getString(1));
                try {
                    String context = rows.getString(4);
                    if (context == null || !localSite.equals(rows.getString(2))) {
                        unknown.add(id);
                        continue;
                    }
                    var execution = SubsetHistory.decode(context);
                    if (!db.getId().equals(execution.databaseId()) || !db.getInternalName().equals(execution.databaseName())
                            || !execution.views().isEmpty() || db.getTables() == null) {
                        unknown.add(id);
                        continue;
                    }
                    Set<String> references = new HashSet<>();
                    SubsetHistory.rewrite(rows.getString(3), db.getInternalName(), name -> {
                        references.add(name);
                        return "SELECT 1";
                    });
                    boolean proven = !references.isEmpty() && references.equals(execution.tables().keySet())
                            && execution.tables().entrySet().stream().allMatch(entry -> entry.getValue().nativeOnly()
                            && db.getTables().stream().filter(t -> t.getId().equals(entry.getValue().tableId())
                            && t.getInternalName().equals(entry.getKey())).count() == 1);
                    if (!proven) unknown.add(id);
                    else if (execution.tables().values().stream().anyMatch(b -> table.getId().equals(b.tableId()))) affected.add(id);
                    else unrelated.add(id);
                } catch (RuntimeException invalidExecution) {
                    unknown.add(id);
                }
            }
        }
        // A canonical query ID must have the same dependency identity throughout history.
        for (UUID id : affected) if (unrelated.contains(id)) unknown.add(id);
        affected.removeAll(unknown);
        unrelated.removeAll(unknown);
        return new SubsetInventory(1, db.getId(), table.getId(), affected, unknown, unrelated);
    }

    static void requireSubsetAvailable(Connection c, UUID subset) throws SQLException {
        if (subset != null && hasReceipts(c) && any(c, "SELECT 1 FROM " + RECEIPTS
                + " WHERE schema_name=DATABASE() AND JSON_CONTAINS(affected_subsets,JSON_QUOTE(?)) LIMIT 1", subset.toString())) {
            throw new ResponseStatusException(HttpStatus.GONE, "Subset data is permanently unavailable");
        }
    }

    private static long generation(Connection c, String name) throws SQLException {
        try (var query = c.prepareStatement("SELECT TABLE_ID FROM information_schema.INNODB_SYS_TABLES"
                + " WHERE BINARY NAME=CONCAT(DATABASE(),'/',?)")) {
            query.setString(1, name);
            try (var rows = query.executeQuery()) { return rows.next() ? rows.getLong(1) : -1; }
        }
    }

    private static Receipt receipt(Connection c, Database db, Table table) throws SQLException {
        if (!hasReceipts(c)) return null;
        try (var q = c.prepareStatement("SELECT operation_id,internal_name,physical_id,complete FROM " + RECEIPTS
                + " WHERE database_id=? AND table_id=?")) {
            q.setString(1, db.getId().toString());
            q.setString(2, table.getId().toString());
            try (var r = q.executeQuery()) {
                return r.next() ? new Receipt(UUID.fromString(r.getString(1)), r.getString(2), r.getLong(3), r.getBoolean(4)) : null;
            }
        }
    }

    public static boolean databaseHasPurge(Connection c) throws SQLException {
        return hasReceipts(c) && any(c, "SELECT 1 FROM " + RECEIPTS + " WHERE schema_name=DATABASE() LIMIT 1");
    }

    public static boolean reserved(Connection c, UUID tableId, String name) throws SQLException {
        return hasReceipts(c) && any(c, "SELECT 1 FROM " + RECEIPTS + " WHERE schema_name=DATABASE() AND (table_id=? OR internal_name=?)",
                tableId == null ? null : tableId.toString(), name);
    }

    static boolean isPrivateSchema(String schema) {
        return PRIVATE_SCHEMA.equalsIgnoreCase(schema);
    }

    static void protectPrivateSchemaGrant(Connection c, String schema) throws SQLException {
        if (any(c, "SELECT 1 WHERE LOWER(?) LIKE LOWER(?)", PRIVATE_SCHEMA, schema)) {
            throw new SQLException("Database grant pattern overlaps the private purge schema");
        }
    }

    private static boolean privateSchemaExists(Connection c) throws SQLException {
        return any(c, "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME=?", PRIVATE_SCHEMA);
    }

    private static boolean hasReceipts(Connection c) throws SQLException {
        return any(c, "SELECT 1 FROM information_schema.TABLES t WHERE TABLE_SCHEMA=?"
                + " AND TABLE_NAME='table_receipts' AND ENGINE='InnoDB' AND TABLE_COMMENT='dbrepo:table-purge:v1'", PRIVATE_SCHEMA);
    }

    private static void prepareReceipts(Connection c) throws SQLException {
        if (hasReceipts(c)) return;
        // Never install into an existing schema. If concurrent first-use or a crash occurs between
        // these DDL statements, recheck provenance on retry and leave an ambiguous namespace alone.
        try (var ddl = c.createStatement()) {
            ddl.execute("CREATE DATABASE " + PRIVATE_SCHEMA);
            ddl.execute("CREATE TABLE " + RECEIPTS + """
                     (database_id CHAR(36) NOT NULL, table_id CHAR(36) PRIMARY KEY,
                      operation_id CHAR(36) NOT NULL UNIQUE, schema_name VARCHAR(64) NOT NULL,
                      internal_name VARCHAR(64) NOT NULL, UNIQUE (schema_name,internal_name),
                      physical_id BIGINT NOT NULL, affected_subsets JSON NOT NULL,
                      complete BOOLEAN NOT NULL DEFAULT FALSE) ENGINE=InnoDB COMMENT='dbrepo:table-purge:v1'
                    """);
        }
    }

    private static boolean exists(Connection c, String table) throws SQLException {
        return any(c, "SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?", table);
    }

    private static boolean any(Connection c, String sql, String... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) s.setString(i + 1, args[i]);
            try (var r = s.executeQuery()) { return r.next(); }
        }
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }
}
