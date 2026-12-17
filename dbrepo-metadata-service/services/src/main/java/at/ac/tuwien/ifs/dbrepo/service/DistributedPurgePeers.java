package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.Table;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TablePurgeJobRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TableRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob.Status;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class DistributedPurgePeers {
    public static final String PATH = "/api/v1/database/{databaseId}/table/{tableId}/purge/peer/{operationId}";

    public record Member(String site, UUID databaseId, UUID tableId) {
        static Member from(PurgeSite site) {
            return new Member(site.getSite(), site.getSiteDatabaseId(), site.getSiteTableId());
        }
    }

    /** Stable across every phase and retry, including after erasure. */
    public record Assignment(UUID operationId, Member origin, List<Member> sites, String requestedBy, String reason) {
        static Assignment from(TablePurgeJob job) {
            return new Assignment(job.getOperationId(),
                    new Member(job.getCoordinatorSite(), job.getOriginDatabaseId(), job.getOriginTableId()),
                    job.getSites().stream().map(Member::from).toList(), job.getRequestedBy(), job.getReason());
        }
    }

    public record Manifest(Assignment assignment, Status status) {
        public boolean committed() {
            return status == Status.COMMITTING || status == Status.COMPLETED;
        }
    }

    public record Acknowledgement(Assignment assignment, Member participant, PurgeSite.Phase phase, String detail) {}

    private final TablePurgeJobRepository jobs;
    private final DatabaseRepository databases;
    private final TableRepository tables;
    private final RestTemplate client;
    private final ReplicationPeers peers;
    private final String baseUrl;

    public DistributedPurgePeers(TablePurgeJobRepository jobs, DatabaseRepository databases, TableRepository tables,
                                 @Qualifier("purgePeerRestTemplate") RestTemplate client,
                                 ReplicationPeers peers, @Value("${dbrepo.baseUrl}") String baseUrl) {
        this.jobs = jobs;
        this.databases = databases;
        this.tables = tables;
        this.client = client;
        this.peers = peers;
        this.baseUrl = baseUrl;
    }

    @Transactional(readOnly = true)
    public Manifest manifest(UUID db, UUID table, UUID operation) {
        final var job = jobs.findByDatabaseIdAndTableId(db, table)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        final var assignment = Assignment.from(job);
        require(operation.equals(job.getOperationId()) && local(db, table).equals(assignment.origin()),
                "No primary purge manifest for this operation");
        validateRoster(assignment);
        return new Manifest(assignment, job.getStatus());
    }

    /** Only the local replica mappings choose the callback URL and both source resource IDs. */
    @Transactional
    public Acknowledgement enroll(UUID db, UUID tableId, UUID operation) {
        final Database database = databases.findForUpdateById(db)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        final Table table = tables.lockForPurge(tableId).filter(t -> db.equals(t.getTdbid()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        require(table.getArchivedAt() != null, "Participant table must be archived");
        final var participant = local(db, tableId);
        final String originSite = allowedSite(database.getCreationLocation());
        require(!participant.site().equals(originSite) && originSite.equals(canonical(table.getCreationLocation())),
                "Database and table must be replicas of the same primary");
        if (database.getOriginOwnerSite() != null) {
            require(originSite.equals(canonical(database.getOriginOwnerSite())), "Conflicting replica owner origin");
        }
        final Map<String, UUID> remoteDbs = new HashMap<>();
        database.getReplicaUrls().forEach(r -> addMapping(remoteDbs, r.getUrl(), r.getReplicaDatabaseId()));
        final Map<String, UUID> remoteTables = new HashMap<>();
        table.getReplicaUrls().forEach(r -> addMapping(remoteTables, r.getUrl(), r.getReplicaTableId()));
        final Member origin = new Member(originSite, remoteDbs.get(originSite), remoteTables.get(originSite));
        require(origin.databaseId() != null && origin.tableId() != null, "Missing reciprocal source mapping");

        final var existing = jobs.lockByTableId(tableId);
        if (existing.isPresent()) {
            final TablePurgeJob job = existing.get();
            final Assignment saved = Assignment.from(job);
            require(operation.equals(job.getOperationId()) && origin.equals(saved.origin())
                    && saved.sites().contains(participant), "Conflicting purge enrollment");
            validateLocalMappings(saved, remoteDbs, remoteTables);
            return acknowledge(job, participant);
        }
        final Manifest manifest = fetchManifest(origin, operation);
        final Assignment verified = manifest.assignment();
        require(!manifest.committed(), "Participant lost its durable preparation");
        require(verified.sites().contains(participant), "Primary roster does not identify this replica");
        validateLocalMappings(verified, remoteDbs, remoteTables);
        final var job = new TablePurgeJob(db, tableId, verified.requestedBy(), verified.reason());
        job.coordinate(operation, originSite, origin.databaseId(), origin.tableId(), table.getInternalName(),
                verified.sites().stream().map(r -> new PurgeSite(r.site(), r.databaseId(), r.tableId())).toList());
        jobs.save(job);
        return acknowledge(job, participant);
    }

    /** Only a matching durable decision at the enrolled primary can release a prepared participant. */
    public boolean committed(TablePurgeJob participant) {
        final Assignment saved = Assignment.from(participant);
        final Member here = local(participant.getDatabaseId(), participant.getTableId());
        require(!here.site().equals(saved.origin().site()) && saved.sites().contains(here),
                "Missing local participant in the durable roster");
        final Manifest manifest = fetchManifest(saved.origin(), saved.operationId());
        require(saved.equals(manifest.assignment()), "Primary purge manifest changed");
        return manifest.committed();
    }

    public Acknowledgement status(TablePurgeJob primary, PurgeSite target) {
        final Assignment expected = Assignment.from(primary);
        final Member recipient = Member.from(target);
        require(local(primary.getDatabaseId(), primary.getTableId()).equals(expected.origin())
                        && !recipient.site().equals(expected.origin().site()) && expected.sites().contains(recipient),
                "Invalid participant poll");
        final var ack = exchange(recipient, expected.operationId(), HttpMethod.POST, Acknowledgement.class);
        require(expected.equals(ack.assignment()) && recipient.equals(ack.participant()) && ack.phase() != null,
                "Unrecognized purge acknowledgement");
        require(ack.phase() != PurgeSite.Phase.COMPLETED || new Manifest(expected, primary.getStatus()).committed(),
                "Participant completed before the primary commit");
        return ack;
    }

    private Manifest fetchManifest(Member origin, UUID operation) {
        final Manifest manifest = exchange(origin, operation, HttpMethod.GET, Manifest.class);
        final Assignment assignment = manifest.assignment();
        require(assignment != null && operation.equals(assignment.operationId()) && origin.equals(assignment.origin()),
                "Unrecognized primary purge manifest");
        require(manifest.status() == Status.INVENTORY || manifest.status() == Status.FENCING
                        || manifest.status() == Status.PREPARED || manifest.committed(),
                "Primary purge operation is inactive");
        validateRoster(assignment);
        return manifest;
    }

    private <T> T exchange(Member member, UUID operation, HttpMethod method, Class<T> type) {
        final String site = allowedSite(member.site());
        final var response = client.exchange(site + PATH, method, HttpEntity.EMPTY, type,
                member.databaseId(), member.tableId(), operation);
        require(response.getStatusCode() == HttpStatus.OK && response.getBody() != null, "Invalid purge peer response");
        return response.getBody();
    }

    private Acknowledgement acknowledge(TablePurgeJob job, Member participant) {
        final PurgeSite.Phase phase = switch (job.getStatus()) {
            case PREPARED, COMMITTING -> PurgeSite.Phase.PREPARED;
            case COMPLETED -> PurgeSite.Phase.COMPLETED;
            default -> PurgeSite.Phase.WAITING;
        };
        return new Acknowledgement(Assignment.from(job), participant, phase, job.getLastError());
    }

    private void validateRoster(Assignment assignment) {
        require(assignment.sites() != null && assignment.sites().size() >= 2
                        && assignment.sites().contains(assignment.origin()) && assignment.requestedBy() != null
                        && !assignment.requestedBy().isBlank() && assignment.requestedBy().length() <= 255
                        && assignment.reason() != null && !assignment.reason().isBlank() && assignment.reason().length() <= 2048,
                "Incomplete primary purge manifest");
        final var sites = new HashSet<String>();
        for (Member member : assignment.sites()) {
            require(member != null && member.site() != null && member.site().equals(canonical(member.site()))
                            && member.databaseId() != null && member.tableId() != null && sites.add(member.site()),
                    "Incomplete or duplicate site mapping in purge manifest");
        }
    }

    private void validateLocalMappings(Assignment assignment, Map<String, UUID> dbs, Map<String, UUID> tables) {
        final Map<String, Member> members = new HashMap<>();
        assignment.sites().forEach(member -> members.put(member.site(), member));
        dbs.forEach((site, id) -> require(members.containsKey(site) && (id == null || id.equals(members.get(site).databaseId())),
                "Replica database mapping conflicts with primary roster"));
        tables.forEach((site, id) -> require(members.containsKey(site) && (id == null || id.equals(members.get(site).tableId())),
                "Replica table mapping conflicts with primary roster"));
    }

    private void addMapping(Map<String, UUID> mappings, String url, UUID id) {
        final String site = canonical(url);
        require(!mappings.containsKey(site), "Duplicate site in local replica mappings");
        mappings.put(site, id);
    }

    private Member local(UUID db, UUID table) {
        return new Member(canonical(baseUrl), db, table);
    }

    private static String canonical(String site) {
        require(site != null && !site.isBlank(), "Missing purge site URL");
        try {
            return new ReplicationPeers(site).requireAllowedSite(site);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Invalid purge site URL");
        }
    }

    private String allowedSite(String site) {
        try {
            return peers.requireAllowedSite(site);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Untrusted purge peer");
        }
    }

    private static void require(boolean valid, String detail) {
        if (!valid) throw new ResponseStatusException(HttpStatus.CONFLICT, detail);
    }
}
