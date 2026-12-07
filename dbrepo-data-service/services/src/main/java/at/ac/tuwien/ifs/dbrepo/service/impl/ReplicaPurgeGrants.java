package at.ac.tuwien.ifs.dbrepo.service.impl;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.AccessType;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicationCreation;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationSites;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

/** Recognizes only the direct SQL privileges previously provisioned for the replica's HTTP service identity. */
final class ReplicaPurgeGrants {
    static final String MANAGED = "managed_replica_sql_grant";
    private static final Set<String> LEGACY = Set.of("SELECT", "CREATE", "CREATE VIEW", "CREATE ROUTINE",
            "CREATE TEMPORARY TABLES", "LOCK TABLES", "INDEX", "TRIGGER", "INSERT", "UPDATE", "DELETE");
    enum Grant { UNKNOWN, UNSAFE, READER, LEGACY_WRITER }

    private ReplicaPurgeGrants() {}

    static Grant inspect(Connection c, Database db, String site, String user) throws SQLException {
        if (user == null || !user.matches("[A-Za-z0-9_-]{1,80}") || db.getContainer() == null
                || db.getContainer().getId() == null || user.equals(db.getContainer().getUsername())
                || !ReplicationSites.isReplica(db.getCreationLocation(), site)
                || db.getReplicaUrls() == null || db.getReplicaUrls().get(db.getCreationLocation()) == null
                || !ReplicationCreation.databaseName(db.getId()).equals(db.getInternalName())
                || !(user.equals(db.getOwnedBy()) || db.getAccesses() != null && db.getAccesses().stream().anyMatch(a ->
                user.equals(a.getUsername()) && a.getType() == AccessType.WRITE_ALL))) return Grant.UNKNOWN;
        var source = db.getReplicaUrls().get(db.getCreationLocation());
        var parent = db.getContainer().getId();
        if (!db.getId().equals(ReplicationCreation.localId("DATABASE", parent, db.getCreationLocation(), source, site))
                && !db.getId().equals(ReplicationCreation.localId("DATABASE", parent, db.getCreationLocation(), source))) return Grant.UNKNOWN;
        if (!ReplicaDdl.isReplicaDatabase(c, db.getInternalName()) || !any(c, "SELECT 1 FROM dbrepo_replication_ddl"
                + " WHERE object_name='' AND payload_hash=SHA2(?,256)", db.getId().toString())) return Grant.UNKNOWN;
        String account = "'" + user + "'@'%'";
        // A wildcard schema grant must not control another existing database. Host-specific accounts,
        // inherited roles, proxy privileges, global privileges and independent grants are not ours to modify.
        if (any(c, "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME<>DATABASE() AND SCHEMA_NAME LIKE DATABASE()")
                || any(c, "SELECT 1 FROM mysql.user WHERE User=? AND Host<>'%'", user)
                || any(c, "SELECT 1 FROM mysql.roles_mapping WHERE User=? AND Host='%'", user)
                || any(c, "SELECT 1 FROM mysql.proxies_priv WHERE User=? AND Host='%'", user)
                || any(c, "SELECT 1 FROM information_schema.USER_PRIVILEGES WHERE GRANTEE=? AND (PRIVILEGE_TYPE<>'USAGE' OR IS_GRANTABLE='YES')", account)
                || any(c, "SELECT 1 FROM mysql.procs_priv WHERE User=? AND Host='%' AND Db=DATABASE()", user)
                || any(c, "SELECT 1 FROM mysql.columns_priv WHERE User=? AND Host='%' AND Db=DATABASE()", user)
                || any(c, "SELECT 1 FROM information_schema.TABLE_PRIVILEGES WHERE TABLE_SCHEMA IN (DATABASE(),'dbrepo_purge_internal')"
                        + " AND REPLACE(GRANTEE,CHAR(39),'')<>CURRENT_USER() AND (GRANTEE=? OR PRIVILEGE_TYPE NOT IN ('SELECT','SHOW VIEW'))", account)
                || any(c, "SELECT 1 FROM information_schema.SCHEMA_PRIVILEGES WHERE (DATABASE() LIKE TABLE_SCHEMA OR 'dbrepo_purge_internal' LIKE TABLE_SCHEMA)"
                        + " AND REPLACE(GRANTEE,CHAR(39),'')<>CURRENT_USER() AND NOT (GRANTEE=? AND TABLE_SCHEMA=DATABASE())"
                        + " AND PRIVILEGE_TYPE NOT IN ('SELECT','SHOW VIEW','USAGE')", account)) return Grant.UNSAFE;
        Set<String> privileges = new HashSet<>();
        try (var sql = c.prepareStatement("SELECT PRIVILEGE_TYPE,IS_GRANTABLE FROM information_schema.SCHEMA_PRIVILEGES WHERE GRANTEE=? AND TABLE_SCHEMA=DATABASE()")) {
            sql.setString(1, account);
            try (var rows = sql.executeQuery()) {
                while (rows.next()) {
                    if ("YES".equals(rows.getString(2))) return Grant.UNSAFE;
                    privileges.add(rows.getString(1));
                }
            }
        }
        if (privileges.equals(LEGACY)) return Grant.LEGACY_WRITER;
        if (privileges.isEmpty()) return Grant.UNKNOWN;
        return privileges.equals(Set.of("SELECT")) ? Grant.READER : Grant.UNSAFE;
    }

    static void reconcile(Connection c, Database db, String site, String user) throws SQLException {
        Grant grant = inspect(c, db, site, user);
        if (grant == Grant.UNKNOWN) return;
        if (grant == Grant.UNSAFE) throw new SQLException("Replica SQL grant changed since inventory");
        // A connection with a different default schema may have a transaction spanning this database.
        // Leave those sessions alone and retry when the dedicated account is idle.
        if (any(c, "SELECT 1 FROM information_schema.PROCESSLIST WHERE USER=? AND (DB IS NULL OR DB<>DATABASE())", user))
            throw new SQLException("Replica SQL service account has sessions outside this database; retry preparation");
        if (grant == Grant.LEGACY_WRITER) {
            var revoked = new TreeSet<>(LEGACY);
            revoked.remove("SELECT");
            try (var statement = c.createStatement()) {
                statement.execute("REVOKE " + String.join(",", revoked) + " ON " + TupleVersionHistory.quote(db.getInternalName())
                        + ".* FROM " + TupleVersionHistory.quote(user) + "@'%'");
            }
        }
        // Repeat draining on a SELECT-only retry in case the process died immediately after REVOKE.
        var sessions = new ArrayList<Long>();
        try (var sql = c.prepareStatement("SELECT ID FROM information_schema.PROCESSLIST WHERE USER=? AND DB=DATABASE()")) {
            sql.setString(1, user);
            try (var rows = sql.executeQuery()) { while (rows.next()) sessions.add(rows.getLong(1)); }
        }
        try (var sql = c.createStatement()) {
            for (long id : sessions) try {
                sql.execute("KILL CONNECTION " + id);
            } catch (SQLException closed) {
                if (closed.getErrorCode() != 1094) throw closed;
            }
        }
        for (long id : sessions) {
            if (any(c, "SELECT 1 FROM information_schema.PROCESSLIST WHERE ID=? AND USER=?", Long.toString(id), user))
                throw new SQLException("Waiting for the revoked SQL session to close");
        }
        if (any(c, "SELECT 1 FROM information_schema.PROCESSLIST p LEFT JOIN information_schema.INNODB_TRX t"
                + " ON p.ID=t.trx_mysql_thread_id WHERE p.USER=? AND (p.DB IS NULL OR p.DB<>DATABASE() OR t.trx_id IS NOT NULL)", user))
            throw new SQLException("Replica SQL session changed during reconciliation; retry preparation");
        if (inspect(c, db, site, user) != Grant.READER)
            throw new SQLException("Cannot confirm SELECT-only replica service grant");
    }

    private static boolean any(Connection c, String query, String... args) throws SQLException {
        try (var sql = c.prepareStatement(query)) {
            for (int i = 0; i < args.length; i++) sql.setString(i + 1, args[i]);
            try (var rows = sql.executeQuery()) { return rows.next(); }
        }
    }
}
