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
    @Value("${dbrepo.replication.username:replication}")
    private String replicationUsername = "replication";

    public TablePurgeService(ReplicationActivationService activation,
                             @Qualifier("metadataServiceRestTemplate") RestTemplate metadata,
                             @Value("${dbrepo.baseUrl}") String localSite) {
        this.activation = activation;
        this.metadata = metadata;
        this.localSite = new ReplicationPeers(localSite).requireAllowedSite(localSite);
    }

    public record Authorization(@JsonProperty("operation_id") UUID operationId, boolean committed,
                                @JsonProperty("affected_subsets") List<UUID> affectedSubsets,
                                @JsonProperty("physical_id") Long physicalId,
                                @JsonProperty("prepared_authorized") boolean preparedAuthorized,
                                @JsonProperty("internal_name") String internalName) {
        public Authorization(UUID operationId, boolean committed, List<UUID> affectedSubsets, Long physicalId) {
            this(operationId, committed, affectedSubsets, physicalId, false, null);
        }
    }
    public enum Phase { LOCAL, PREPARE, COMMIT }
    public record SubsetInventory(int version, @JsonProperty("databaseId") UUID databaseId,
                                  @JsonProperty("tableId") UUID tableId, Set<UUID> affected,
                                  Set<UUID> unresolved, Set<UUID> unrelated) { }
    public record PhysicalInventory(int version, @JsonProperty("databaseId") UUID databaseId,
                                    @JsonProperty("tableId") UUID tableId, @JsonProperty("physicalId") long physicalId,
                                    List<String> blockers) { }
    private record Receipt(UUID operation, String name, long physicalId, boolean complete) { }

    public PhysicalInventory blockers(Database db, Table table) throws SQLException {
        return blockers(db, table, false);
    }

    public PhysicalInventory blockers(Database db, Table table, boolean coordinated) throws SQLException {
        try (var pool = getDataSource(db); var c = pool.getConnection()) {
            Receipt saved = receipt(c, db, table);
            long physical = saved == null ? generation(c, table.getInternalName()) : saved.physicalId();
            return new PhysicalInventory(1, db.getId(), table.getId(), physical,
                    blockers(c, db, table, saved, subsets(c, db, table, coordinated), coordinated));
        }
    }

    public void purge(Database db, Table table, UUID operation) throws SQLException {
        purge(db, table, operation, Phase.LOCAL);
    }

    public void purge(Database db, Table table, UUID operation, Phase phase) throws SQLException {
        boolean coordinated = phase != Phase.LOCAL;
        // Keep the exclusive lock on its own connection across implicit commits of MariaDB DDL.
        try (var guard = activation.lockInventory(db, true);
             var pool = getDataSource(db); var c = pool.getConnection()) {
            var authorization = metadata.getForObject("/api/v1/database/{db}/table/{table}/purge-authorization",
                    Authorization.class, db.getId(), table.getId());
            if (authorization == null || !operation.equals(authorization.operationId())
                    || !(phase == Phase.PREPARE ? authorization.preparedAuthorized() : authorization.committed())
                    || coordinated && authorization.internalName() != null && !authorization.internalName().equals(table.getInternalName())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No committed authorization for this operation");
            }
            c.setAutoCommit(true);
            Receipt saved = receipt(c, db, table);
            if (saved != null && (!saved.operation().equals(operation) || !saved.name().equals(table.getInternalName()))) {
                throw conflict("purge_receipt_identity_conflict");
            }
            if (saved != null && saved.complete()) {
                if (coordinated && (saved.physicalId() < 0 || authorization.physicalId() == null
                        || authorization.physicalId() != saved.physicalId())) throw conflict("participant_generation_conflict");
                return;
            }
            if (coordinated && authorization.committed() && saved == null)
                throw conflict("participant_not_prepared");
            final var inventory = subsets(c, db, table, coordinated);
            final List<String> blockers = blockers(c, db, table, saved, inventory, coordinated);
            long physical = saved == null ? generation(c, table.getInternalName()) : saved.physicalId();
            if (physical < 0 || authorization.physicalId() == null || authorization.physicalId() != physical) {
                blockers.add("authorized_physical_generation_changed");
            }
            if (authorization.affectedSubsets() == null ||
                    !new HashSet<>(authorization.affectedSubsets()).equals(inventory.affected())) {
                blockers.add("affected_subsets_changed");
            }
            if (phase == Phase.PREPARE && (blockers.isEmpty() || blockers.equals(List.of(ReplicaPurgeGrants.MANAGED)))) {
                ReplicaPurgeGrants.reconcile(c, db, localSite, replicationUsername);
                blockers.remove(ReplicaPurgeGrants.MANAGED);
                blockers.addAll(blockers(c, db, table, saved, inventory, true));
            }
            if (!blockers.isEmpty()) {
                if (saved != null) throw new SQLException("Reserved purge requires reconciliation: " + blockers);
                throw conflict(String.join(", ", blockers));
            }
            if (saved == null) {
                prepareReceipts(c);
                if (phase == Phase.PREPARE) c.setAutoCommit(false);
                try (var insert = c.prepareStatement("INSERT INTO " + RECEIPTS +
                        " (database_id,table_id,operation_id,internal_name,physical_id,affected_subsets,schema_name,mapped_ids) VALUES (?,?,?,?,?,?,DATABASE(),?)")) {
                    insert.setString(1, db.getId().toString());
                    insert.setString(2, table.getId().toString());
                    insert.setString(3, operation.toString());
                    insert.setString(4, table.getInternalName());
                    insert.setLong(5, physical);
                    insert.setString(6, jsonIds(inventory.affected()));
                    insert.setString(7, jsonIds(table.getReplicaUrls() == null ? Set.of() : table.getReplicaUrls().values()));
                    insert.executeUpdate();
                }
                saved = new Receipt(operation, table.getInternalName(), physical, false);
            }
            if (coordinated && !any(c, "SELECT 1 FROM " + RECEIPTS
                    + " WHERE database_id=? AND table_id=? AND mapped_ids=?", db.getId().toString(), table.getId().toString(),
                    jsonIds(table.getReplicaUrls() == null ? Set.of() : table.getReplicaUrls().values())))
                throw conflict("participant_mapping_changed");
            if (phase == Phase.PREPARE) {
                if (exists(c, "tuple_replication_notification_outbox"))
                    update(c, "UPDATE tuple_replication_notification_outbox SET status='FENCED' WHERE table_id=? AND status<>'SUCCEEDED'",
                            table.getId().toString());
                if (!c.getAutoCommit()) c.commit();
                return;
            }
            if (coordinated) eraseRetained(c, db, table);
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
            try (var finish = c.prepareStatement("UPDATE " + RECEIPTS + " SET complete=TRUE WHERE operation_id=? AND database_id=? AND table_id=?")) {
                finish.setString(1, operation.toString());
                finish.setString(2, db.getId().toString());
                finish.setString(3, table.getId().toString());
                if (finish.executeUpdate() != 1) throw new SQLException("Missing purge completion receipt");
            }
        }
    }

    public void bootstrap(Database db, UUID tableId, UUID operation, String name) throws SQLException {
        try (var guard = activation.lockInventory(db, true);
             var pool = getDataSource(db); var c = pool.getConnection()) {
            var auth = metadata.getForObject("/api/v1/database/{db}/table/{table}/purge-authorization",
                    Authorization.class, db.getId(), tableId);
            if (auth == null || !operation.equals(auth.operationId()) || !auth.committed() || auth.physicalId() != null
                    || !java.util.Objects.equals(name, auth.internalName())
                    || auth.affectedSubsets() == null || auth.affectedSubsets().stream().anyMatch(java.util.Objects::isNull)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing committed bootstrap tombstone");
            }
            installBootstrap(c, db, tableId, operation, name, auth.affectedSubsets());
        }
    }

    static void installBootstrap(Connection c, Database db, UUID tableId, UUID operation, String name,
                                 java.util.Collection<UUID> affectedSubsets) throws SQLException {
        if (name == null || !name.matches("[a-zA-Z0-9_]{1,64}") || isPrivateSchema(db.getInternalName())
                || name.matches("(?i)(qs_|dbrepo_|_dbrepo_|tuple_replication_|replication_).*")) throw conflict("invalid_bootstrap_identity");
        if (operation == null || tableId == null || affectedSubsets == null || affectedSubsets.stream().anyMatch(java.util.Objects::isNull))
            throw conflict("invalid_bootstrap_manifest");
        var table = Table.builder().id(tableId).internalName(name).build();
        var saved = receipt(c, db, table);
        boolean replay = saved != null && saved.complete() && saved.physicalId() == -1 && saved.operation().equals(operation)
                && saved.name().equals(name) && any(c, "SELECT 1 FROM " + RECEIPTS + " WHERE database_id=? AND table_id=? AND affected_subsets=?",
                db.getId().toString(), tableId.toString(), jsonIds(affectedSubsets));
        if (saved != null && !replay || exists(c, name) || exists(c, TupleVersionHistory.importedName(table))
                || any(c, "SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME REGEXP ?",
                "^_dbrepo_domain_" + tableId.toString().replace("-", "") + "_")
                || exists(c, "replication_history_lineage") && any(c,
                "SELECT 1 FROM replication_history_lineage WHERE binding=?", "target:" + tableId)
                || exists(c, "tuple_replication_inbox") && any(c,
                "SELECT 1 FROM tuple_replication_inbox WHERE source_table_id=? LIMIT 1", tableId.toString())
                || exists(c, "dbrepo_replication_ddl") && any(c, "SELECT 1 FROM dbrepo_replication_ddl WHERE object_name=?", name))
            throw conflict("bootstrap_target_previously_materialized");
        for (String shared : List.of("tuple_replication_inbox", "tuple_replication_heads", "tuple_replication_versions",
                "tuple_replication_timestamps", "tuple_replication_table_heads", "replication_history_snapshots",
                "tuple_replication_notification_outbox")) {
            if (exists(c, shared) && any(c, "SELECT 1 FROM " + shared + " WHERE table_id=? LIMIT 1", tableId.toString()))
                throw conflict("bootstrap_retained_history");
        }
        if (exists(c, "qs_queries")) {
            for (UUID subset : affectedSubsets) {
                if (any(c, "SELECT 1 FROM qs_queries FOR SYSTEM_TIME ALL WHERE id=? LIMIT 1", subset.toString()))
                    throw conflict("bootstrap_affected_subset_previously_materialized");
            }
        }
        if (replay) return;
        prepareReceipts(c);
        update(c, "INSERT INTO " + RECEIPTS
                + " (database_id,table_id,operation_id,schema_name,internal_name,physical_id,affected_subsets,complete)"
                + " VALUES (?,?,?,DATABASE(),?,-1,?,TRUE)", db.getId().toString(), tableId.toString(), operation.toString(), name, jsonIds(affectedSubsets));
    }

    private List<String> blockers(Connection c, Database db, Table table, Receipt saved, SubsetInventory inventory, boolean coordinated) throws SQLException {
        List<String> reasons = new ArrayList<>();
        if (!db.getId().equals(table.getDatabaseId()) || table.getArchivedAt() == null
                || db.getTables() == null || db.getTables().stream().noneMatch(entry ->
                table.getId().equals(entry.getId()) && table.getInternalName().equals(entry.getInternalName())
                        && table.getArchivedAt().equals(entry.getArchivedAt()))) {
            reasons.add("archive_identity");
        }
        if (!coordinated && (ReplicationSites.isReplica(db.getCreationLocation(), localSite)
                || ReplicationSites.isReplica(table.getCreationLocation(), localSite)
                || db.getReplicaUrls() != null && !db.getReplicaUrls().isEmpty()
                || table.getReplicaUrls() != null && !table.getReplicaUrls().isEmpty())) reasons.add("replicated_table");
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
        var managedGrant = coordinated ? ReplicaPurgeGrants.inspect(c, db, localSite, replicationUsername)
                : ReplicaPurgeGrants.Grant.UNKNOWN;
        if (managedGrant == ReplicaPurgeGrants.Grant.UNSAFE || any(c, "SELECT 1 FROM information_schema.SCHEMA_PRIVILEGES WHERE"
                + " (DATABASE() LIKE TABLE_SCHEMA OR ? LIKE TABLE_SCHEMA) AND PRIVILEGE_TYPE NOT IN ('SELECT','SHOW VIEW','USAGE')"
                + " AND REPLACE(GRANTEE,CHAR(39),'')<>CURRENT_USER() LIMIT 1", PRIVATE_SCHEMA)
                || any(c, "SELECT 1 FROM information_schema.TABLE_PRIVILEGES WHERE TABLE_SCHEMA IN (DATABASE(),?)"
                        + " AND PRIVILEGE_TYPE NOT IN ('SELECT','SHOW VIEW') AND REPLACE(GRANTEE,CHAR(39),'')<>CURRENT_USER() LIMIT 1", PRIVATE_SCHEMA)) {
            boolean managed = managedGrant == ReplicaPurgeGrants.Grant.LEGACY_WRITER;
            reasons.add(managed ? ReplicaPurgeGrants.MANAGED : "direct_sql_writer_grants");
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
        if (coordinated) {
            inventoryReplication(c, db, table, reasons);
            if (any(c, "SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()"
                    + " AND (LEFT(TABLE_NAME,13)='_dbrepo_hash_' OR LEFT(TABLE_NAME,14)='_dbrepo_query_') LIMIT 1"))
                reasons.add("unresolved_query_worktable");
            if (exists(c, "qs_subset_results") || exists(c, "qs_subset_result_rows")) reasons.add("legacy_subset_results");
            if (exists(c, "tuple_replication_notification_outbox") && any(c,
                    "SELECT 1 FROM tuple_replication_notification_outbox WHERE table_id=?"
                    + " AND (event_sequence IS NULL OR database_id<>? OR status='PROCESSING' OR claim_token IS NOT NULL) LIMIT 1",
                    table.getId().toString(), db.getId().toString())) reasons.add("unresolved_or_inflight_journal");
            return reasons;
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
            return subsets(c, db, table, false);
        }
    }

    public SubsetInventory subsets(Database db, Table table, boolean coordinated) throws SQLException {
        try (var pool = getDataSource(db); var c = pool.getConnection()) {
            return subsets(c, db, table, coordinated);
        }
    }

    private SubsetInventory subsets(Connection c, Database db, Table table, boolean coordinated) throws SQLException {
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
                    String origin = rows.getString(2);
                    boolean local = localSite.equals(origin);
                    if (context == null || (!coordinated && !local)) {
                        unknown.add(id);
                        continue;
                    }
                    var dependencies = dependencies(db, origin, local, rows.getString(3), context, coordinated);
                    if (dependencies.contains(table.getId())) affected.add(id);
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

    private static Set<UUID> dependencies(Database db, String origin, boolean local, String query,
                                          String context, boolean coordinated) {
        var execution = SubsetHistory.decode(context);
        UUID mappedDb = local ? db.getId() : db.getReplicaUrls() == null ? null : db.getReplicaUrls().get(origin);
        if (!execution.databaseId().equals(mappedDb) || local && !db.getInternalName().equals(execution.databaseName())
                || !execution.views().isEmpty() || db.getTables() == null) throw conflict("unknown_subset_database_or_view");
        Set<String> references = new HashSet<>();
        SubsetHistory.rewrite(query, execution.databaseName(), name -> {
            references.add(name);
            return "SELECT 1";
        });
        if (references.isEmpty() || !references.equals(execution.tables().keySet())) throw conflict("unknown_subset_references");
        Set<UUID> result = new HashSet<>();
        for (var entry : execution.tables().entrySet()) {
            if (!coordinated && !entry.getValue().nativeOnly()) throw conflict("subset_replication_history");
            var matched = db.getTables().stream().filter(table -> entry.getValue().tableId().equals(local ? table.getId()
                    : table.getReplicaUrls() == null ? null : table.getReplicaUrls().get(origin))).toList();
            if (matched.size() != 1 || !matched.getFirst().getInternalName().equals(entry.getKey()))
                throw conflict("unknown_subset_table_mapping");
            result.add(matched.getFirst().getId());
        }
        return result;
    }

    public static void requireIncomingSubsetAvailable(Connection c, Database db, String localSite,
            at.ac.tuwien.ifs.dbrepo.core.api.replication.SubsetReplicationDto incoming) throws SQLException {
        if (!databaseHasPurge(c)) return;
        requireSubsetAvailable(c, incoming.queryId());
        if (incoming.executionContext() == null) throw conflict("unknown_subset_dependencies");
        var ids = dependencies(db, incoming.originSite(), localSite.equals(incoming.originSite()),
                incoming.query(), incoming.executionContext(), true);
        for (UUID id : ids) if (reserved(c, id, null)) throw conflict("subset_target_reserved");
    }

    public static String availableSubsetPredicate(Connection c) throws SQLException {
        if (!hasReceipts(c)) return "TRUE";
        return "NOT EXISTS (SELECT 1 FROM " + RECEIPTS + " p WHERE p.schema_name=DATABASE()"
                + " AND JSON_CONTAINS(p.affected_subsets,JSON_QUOTE(qs_queries.id)))";
    }

    private static final List<String> SHARED = List.of("tuple_replication_inbox", "tuple_replication_versions",
            "tuple_replication_heads", "tuple_replication_table_heads");

    private void inventoryReplication(Connection c, Database db, Table table, List<String> reasons) throws SQLException {
        var mappings = table.getReplicaUrls();
        if (mappings != null && mappings.entrySet().stream().anyMatch(e -> e.getValue() == null || db.getReplicaUrls() == null
                || db.getReplicaUrls().get(e.getKey()) == null || db.getTables().stream().filter(t -> t.getReplicaUrls() != null
                && e.getValue().equals(t.getReplicaUrls().get(e.getKey()))).count() != 1)) reasons.add("ambiguous_replica_identity");

        // All retained stores must support transactional deletes and have the expected scope columns.
        var stores = java.util.Map.ofEntries(
                java.util.Map.entry("dbrepo_replication_ddl", "object_name,payload_hash"),
                java.util.Map.entry("tuple_replication_timestamps", "table_id,database_id,site_url"),
                java.util.Map.entry("tuple_replication_notification_outbox", "table_id,database_id,id,event_sequence,http_method,payload,status,last_error,claim_token,claim_until,next_attempt_at"),
                java.util.Map.entry("tuple_replication_versions", "table_id"),
                java.util.Map.entry("tuple_replication_heads", "table_id"),
                java.util.Map.entry("tuple_replication_inbox", "table_id"),
                java.util.Map.entry("tuple_replication_table_heads", "table_id"),
                java.util.Map.entry("replication_history_chunks", "snapshot_id"),
                java.util.Map.entry("replication_history_current_keys", "snapshot_id"),
                java.util.Map.entry("replication_history_snapshots", "snapshot_id,table_id"),
                java.util.Map.entry("replication_history_lineage", "binding"));
        String imported = TupleVersionHistory.importedName(table);
        if (exists(c, imported) && !any(c, "SELECT 1 FROM information_schema.STATISTICS"
                + " WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND INDEX_NAME='imported_master_version' AND NON_UNIQUE=0"
                + " GROUP BY INDEX_NAME HAVING GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX)='replication_key,_master_site_ts'", imported))
            reasons.add("unverified_imported_history");
        String domainPrefix = "_dbrepo_domain_" + table.getId().toString().replace("-", "") + "_";
        if (any(c, "SELECT 1 FROM information_schema.TABLES t WHERE t.TABLE_SCHEMA=DATABASE() AND LEFT(t.TABLE_NAME,CHAR_LENGTH(?))=?"
                + " AND NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS c WHERE c.TABLE_SCHEMA=DATABASE()"
                + " AND c.TABLE_NAME=? AND c.DATA_TYPE IN ('enum','set') AND t.TABLE_NAME=CONCAT(?,c.ORDINAL_POSITION))",
                domainPrefix, domainPrefix, table.getInternalName(), domainPrefix)) reasons.add("unverified_domain_history");
        Set<String> known = new HashSet<>(stores.keySet());
        known.addAll(List.of("qs_queries", "qs_metadata_lock", "qs_subset_outbox", "dbrepo_replication_ddl",
                "replication_activation", "tuple_visibility_counter", "tuple_replication_journal_counter"));
        Set<String> domainPrefixes = new HashSet<>();
        if (db.getTables() != null) for (Table relation : db.getTables()) {
            if (relation.getInternalName().matches("(?i)(qs_|dbrepo_|_dbrepo_|tuple_replication_|replication_).*"))
                reasons.add("research_table_shadows_internal_store");
            known.add(relation.getInternalName());
            known.add(TupleVersionHistory.importedName(relation));
            domainPrefixes.add("_dbrepo_domain_" + relation.getId().toString().replace("-", "") + "_");
        }
        try (var sql = c.prepareStatement("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()");
             var rows = sql.executeQuery()) {
            while (rows.next()) {
                String name = rows.getString(1);
                int suffix = name.lastIndexOf('_') + 1;
                if (!known.contains(name) && !(domainPrefixes.contains(name.substring(0, suffix))
                        && name.substring(suffix).matches("[1-9][0-9]*"))) {
                    reasons.add("unresolved_physical_object:" + name);
                }
            }
        }
        for (var store : stores.entrySet()) {
            if (!exists(c, store.getKey())) continue;
            if (!any(c, "SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?"
                    + " AND TABLE_TYPE='BASE TABLE' AND ENGINE='InnoDB'", store.getKey())) reasons.add("unverified_" + store.getKey());
            try (var sql = c.createStatement()) {
                sql.executeQuery("SELECT " + store.getValue() + " FROM " + store.getKey() + " LIMIT 0").close();
            }
        }
        if (exists(c, "tuple_replication_timestamps")) {
            try (var sql = c.prepareStatement("SELECT DISTINCT site_url,database_id,table_id FROM tuple_replication_timestamps");
                 var rows = sql.executeQuery()) {
                while (rows.next()) {
                    String site = rows.getString(1), dbId = rows.getString(2), tableId = rows.getString(3);
                    boolean local = localSite.equals(site);
                    UUID mappedDb = local ? db.getId() : db.getReplicaUrls() == null ? null : db.getReplicaUrls().get(site);
                    if (mappedDb == null || !mappedDb.toString().equals(dbId) || db.getTables() == null
                            || db.getTables().stream().map(t -> local ? t.getId() : t.getReplicaUrls() == null ? null : t.getReplicaUrls().get(site))
                            .filter(id -> id != null && id.toString().equals(tableId)).count() != 1) {
                        reasons.add("unresolved_timestamp_ownership");
                        break;
                    }
                }
            }
        }
        if (any(c, "SELECT 1 FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA=DATABASE()"
                + " AND (ROUTINE_NAME NOT IN ('hash_query','hash_table','store_query','_store_query') OR SECURITY_TYPE<>'INVOKER') LIMIT 1")
                || any(c, "SELECT 1 FROM information_schema.EVENTS WHERE EVENT_SCHEMA=DATABASE() LIMIT 1"))
            reasons.add("unresolved_routine_or_event_dependencies");
        boolean snapshots = exists(c, "replication_history_snapshots");
        for (String child : List.of("replication_history_chunks", "replication_history_current_keys")) {
            if (snapshots != exists(c, child) || snapshots && any(c, "SELECT 1 FROM " + child
                    + " c LEFT JOIN replication_history_snapshots s ON s.snapshot_id=c.snapshot_id WHERE s.snapshot_id IS NULL LIMIT 1"))
                reasons.add("unresolved_snapshot_ownership");
        }
        if (any(c, "SELECT 1 FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE UNIQUE_CONSTRAINT_SCHEMA=DATABASE()"
                + " AND (REFERENCED_TABLE_NAME REGEXP '^(tuple_replication_|replication_history_|_dbrepo_)') LIMIT 1"))
            reasons.add("retained_store_foreign_key");
    }

    private static void eraseRetained(Connection c, Database db, Table table) throws SQLException {
        String id = table.getId().toString();
        c.setAutoCommit(false);
        try {
            for (String shared : SHARED) if (exists(c, shared)) {
                update(c, "DELETE FROM " + shared + " WHERE table_id=?", id);
            }
            if (exists(c, "tuple_replication_timestamps")) {
                update(c, "DELETE FROM tuple_replication_timestamps WHERE database_id=? AND table_id=?", db.getId().toString(), id);
                if (table.getReplicaUrls() != null) for (var peer : table.getReplicaUrls().entrySet()) {
                    if (db.getReplicaUrls() == null || db.getReplicaUrls().get(peer.getKey()) == null)
                        throw new SQLException("Incomplete timestamp identity mapping");
                    update(c, "DELETE FROM tuple_replication_timestamps WHERE site_url=? AND database_id=? AND table_id=?",
                            peer.getKey(), db.getReplicaUrls().get(peer.getKey()).toString(), peer.getValue().toString());
                }
            }
            if (exists(c, "replication_history_snapshots")) {
                for (String child : List.of("replication_history_current_keys", "replication_history_chunks")) {
                    update(c, "DELETE FROM " + child + " WHERE snapshot_id IN (SELECT snapshot_id FROM replication_history_snapshots WHERE table_id=?)", id);
                }
                update(c, "DELETE FROM replication_history_snapshots WHERE table_id=?", id);
            }
            if (exists(c, "dbrepo_replication_ddl")) update(c,
                    "DELETE FROM dbrepo_replication_ddl WHERE object_name=?", table.getInternalName());
            if (exists(c, "replication_history_lineage")) update(c,
                    "DELETE FROM replication_history_lineage WHERE binding=?", "target:" + id);
            if (exists(c, "tuple_replication_notification_outbox")) {
                update(c, "UPDATE tuple_replication_notification_outbox SET http_method='PURGED', status='SUCCEEDED',"
                        + " payload=JSON_OBJECT('database',JSON_OBJECT('id',database_id),'table',JSON_OBJECT('id',table_id),"
                        + "'eventId',id,'eventSequence',event_sequence), last_error=NULL,claim_token=NULL,claim_until=NULL,next_attempt_at=NULL"
                        + " WHERE table_id=? AND database_id=?", id, db.getId().toString());
            }
            c.commit();
        } catch (SQLException | RuntimeException e) {
            c.rollback();
            throw e;
        } finally { c.setAutoCommit(true); }
        if (exists(c, "qs_subset_outbox")) {
            update(c, "DELETE FROM qs_subset_outbox WHERE EXISTS (SELECT 1 FROM " + RECEIPTS
                    + " r WHERE r.database_id=? AND r.table_id=? AND JSON_CONTAINS(r.affected_subsets,JSON_QUOTE(qs_subset_outbox.query_id)))",
                    db.getId().toString(), id);
        }
        List<String> sidecars = new ArrayList<>();
        sidecars.add(TupleVersionHistory.importedName(table));
        try (var q = c.prepareStatement("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME REGEXP ?")) {
            q.setString(1, "^_dbrepo_domain_" + id.replace("-", "") + "_[0-9]+$");
            try (var rows = q.executeQuery()) { while (rows.next()) sidecars.add(rows.getString(1)); }
        }
        try (var ddl = c.createStatement()) {
            for (String name : sidecars) ddl.execute("DROP TABLE IF EXISTS " + TupleVersionHistory.quote(name));
        }
    }

    private static void update(Connection c, String sql, String... values) throws SQLException {
        try (var statement = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) statement.setString(i + 1, values[i]);
            statement.executeUpdate();
        }
    }

    static boolean journalRedactionComplete(Connection c, UUID db, UUID table) throws SQLException {
        return hasReceipts(c) && any(c, "SELECT 1 FROM " + RECEIPTS
                + " WHERE schema_name=DATABASE() AND database_id=? AND table_id=? AND complete=TRUE AND physical_id>=0",
                db.toString(), table.toString());
    }

    public static boolean completed(Connection c, UUID tableId, String name) throws SQLException {
        return hasReceipts(c) && any(c, "SELECT 1 FROM " + RECEIPTS
                + " WHERE schema_name=DATABASE() AND table_id=? AND internal_name=? AND complete=TRUE",
                tableId.toString(), name);
    }

    public static void requireSubsetAvailable(Connection c, UUID subset) throws SQLException {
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

    private static String jsonIds(java.util.Collection<UUID> ids) {
        return ids.stream().distinct().sorted().map(id -> "\"" + id + "\"")
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
    }

    private static boolean hasMappedIds(Connection c) throws SQLException {
        return any(c, "SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=?"
                + " AND TABLE_NAME='table_receipts' AND COLUMN_NAME='mapped_ids'", PRIVATE_SCHEMA);
    }

    public static boolean reserved(Connection c, UUID tableId, String name) throws SQLException {
        if (!hasReceipts(c)) return false;
        String id = tableId == null ? null : tableId.toString();
        String sql = "SELECT 1 FROM " + RECEIPTS + " WHERE schema_name=DATABASE() AND (table_id=? OR internal_name=?";
        if (hasMappedIds(c)) return any(c, sql + " OR JSON_CONTAINS(mapped_ids, JSON_QUOTE(?)))", id, name, id);
        return any(c, sql + ")", id, name);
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
        if (hasReceipts(c)) {
            if (!hasMappedIds(c)) try (var ddl = c.createStatement()) {
                // Older local-only receipts had globally unique operation and table identities.
                ddl.execute("ALTER TABLE " + RECEIPTS + " DROP PRIMARY KEY, ADD PRIMARY KEY(database_id,table_id),"
                        + " DROP INDEX operation_id, ADD COLUMN mapped_ids JSON NULL");
            }
            return;
        }
        // Never install into an existing schema. If concurrent first-use or a crash occurs between
        // these DDL statements, recheck provenance on retry and leave an ambiguous namespace alone.
        try (var ddl = c.createStatement()) {
            ddl.execute("CREATE DATABASE " + PRIVATE_SCHEMA);
            ddl.execute("CREATE TABLE " + RECEIPTS + """
                     (database_id CHAR(36) NOT NULL, table_id CHAR(36) NOT NULL, PRIMARY KEY(database_id,table_id),
                      operation_id CHAR(36) NOT NULL, schema_name VARCHAR(64) NOT NULL,
                      internal_name VARCHAR(64) NOT NULL, UNIQUE (schema_name,internal_name),
                      physical_id BIGINT NOT NULL, affected_subsets JSON NOT NULL, mapped_ids JSON NULL,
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
