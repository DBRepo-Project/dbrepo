package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.Table;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationSites;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

@Component
public class PurgeRoster {
    private final String baseUrl;
    private final ReplicationPeers peers;

    public PurgeRoster(@Value("${dbrepo.baseUrl}") String baseUrl, ReplicationPeers peers) {
        this.baseUrl = baseUrl;
        this.peers = peers;
    }

    void requirePrimary(Database db, Table table) {
        if (db.isReplicaPrivate() || db.getOriginOwnerSite() != null || db.getReplicationAccessStatus() != null
                || ReplicationSites.isReplica(db.getCreationLocation(), baseUrl)
                || ReplicationSites.isReplica(table.getCreationLocation(), baseUrl)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Request this purge on the primary site");
        }
    }

    // Called with the same database lock that protects mapping registration.
    void initialize(TablePurgeJob job, Database db, Table table) {
        if (db.getReplicaUrls().isEmpty() && table.getReplicaUrls().isEmpty()) {
            job.queue();
            return;
        }
        if (job.getPhysicalId() != null) {
            job.block("A local purge already authorized this physical table. Reconcile its storage receipt before changing scope.");
            return;
        }
        try {
            String origin = new ReplicationPeers(baseUrl).requireAllowedSite(baseUrl);
            Map<String, UUID> databases = new HashMap<>();
            Map<String, UUID> tables = new HashMap<>();
            db.getReplicaUrls().forEach(r -> add(databases, r.getUrl(), r.getReplicaDatabaseId(), origin));
            table.getReplicaUrls().forEach(r -> add(tables, r.getUrl(), r.getReplicaTableId(), origin));
            var targets = new TreeSet<>(databases.keySet());
            targets.addAll(tables.keySet());
            var sites = new ArrayList<PurgeSite>();
            sites.add(new PurgeSite(origin, db.getId(), table.getId()));
            for (String site : targets) {
                if (databases.get(site) == null || tables.get(site) == null) {
                    String detail = "Missing database or table ID for replica " + site;
                    job.block(detail.substring(0, Math.min(255, detail.length())));
                    return;
                }
                sites.add(new PurgeSite(site, databases.get(site), tables.get(site)));
            }
            job.coordinate(job.getOperationId(), origin, db.getId(), table.getId(), table.getInternalName(), sites);
        } catch (IllegalArgumentException ex) {
            // Incomplete bootstrap must be able to finish registration before the same request is retried.
            job.block("Replica mappings are incomplete, conflicting or untrusted. Verify the topology and retry.");
        }
    }

    private void add(Map<String, UUID> mapping, String url, UUID id, String origin) {
        String site = peers.requireAllowedSite(url);
        if (origin.equals(site) || mapping.containsKey(site)) {
            throw new IllegalArgumentException("Incomplete or conflicting replica mapping");
        }
        mapping.put(site, id);
    }
}
