package at.ac.tuwien.ifs.dbrepo.metadata.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;

import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

@Entity
@Getter
@NoArgsConstructor
@Table(name = "mdb_table_purge_jobs")
public class TablePurgeJob {
    public enum Status { QUEUED, AUTHORIZED, BLOCKED, COMPLETED, INVENTORY, FENCING, PREPARED, COMMITTING }

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    private UUID tableId;

    @JdbcTypeCode(Types.VARCHAR)
    @Column(nullable = false, updatable = false)
    private UUID databaseId;

    @JdbcTypeCode(Types.VARCHAR)
    @Column(nullable = false, unique = true, updatable = false)
    private UUID operationId;

    @Column(nullable = false, updatable = false)
    private String requestedBy;

    @Column(nullable = false, length = 2048, updatable = false)
    private String reason;

    private Long physicalId;
    private Instant requestedAt;
    private Instant completedAt;
    private Instant nextAttemptAt;
    private String lastError;
    private int attempts;

    @Enumerated(EnumType.STRING)
    private Status status;

    @Column(length = 512)
    private String coordinatorSite;
    @Column(length = 64)
    private String physicalName;
    @JdbcTypeCode(Types.VARCHAR)
    private UUID originDatabaseId;
    @JdbcTypeCode(Types.VARCHAR)
    private UUID originTableId;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "mdb_table_purge_sites", joinColumns = @JoinColumn(name = "table_id"))
    @OrderColumn(name = "position_no")
    private List<PurgeSite> sites = new ArrayList<>();

    public void coordinate(UUID operation, String origin, UUID db, UUID table, String name, List<PurgeSite> roster) {
        operationId = operation;
        coordinatorSite = origin;
        originDatabaseId = db;
        originTableId = table;
        physicalName = name;
        sites.addAll(roster);
        advance(Status.INVENTORY);
    }

    public static TablePurgeJob bootstrap(UUID localDatabaseId, UUID sourceDatabaseId, UUID sourceTableId,
                                          UUID operation, String origin, String name, String actor,
                                          String reason, Collection<UUID> subsets) {
        var job = new TablePurgeJob(localDatabaseId, sourceTableId, actor, reason);
        job.operationId = operation;
        job.coordinatorSite = origin;
        job.originDatabaseId = sourceDatabaseId;
        job.originTableId = sourceTableId;
        job.physicalName = name;
        job.affectedSubsets.addAll(subsets);
        job.complete(Instant.now());
        return job;
    }

    public void advance(Status next) {
        status = next;
        nextAttemptAt = Instant.now();
        lastError = null;
    }

    @JsonIgnore
    @ElementCollection
    @CollectionTable(name = "mdb_table_purge_subsets", joinColumns = @JoinColumn(name = "table_id"))
    @Column(name = "subset_id", nullable = false)
    @JdbcTypeCode(Types.VARCHAR)
    private Set<UUID> affectedSubsets = new HashSet<>();

    @JsonIgnore
    @ElementCollection
    @CollectionTable(name = "mdb_table_purge_identifiers", joinColumns = @JoinColumn(name = "table_id"))
    @Column(name = "identifier_id", nullable = false)
    @JdbcTypeCode(Types.VARCHAR)
    private Set<UUID> affectedIdentifiers = new HashSet<>();

    public TablePurgeJob(UUID databaseId, UUID tableId, String requestedBy, String reason) {
        this.databaseId = databaseId;
        this.tableId = tableId;
        this.operationId = UUID.randomUUID();
        this.requestedBy = requestedBy;
        this.reason = reason;
        this.requestedAt = Instant.now();
        queue();
    }

    public void queue() {
        status = Status.QUEUED;
        lastError = null;
        nextAttemptAt = Instant.now();
    }

    public void authorize(long physicalId, Collection<UUID> subsets, Collection<UUID> identifiers) {
        if (physicalId <= 0) {
            throw new IllegalArgumentException("Invalid InnoDB table identity");
        }
        this.physicalId = physicalId;
        affectedSubsets.clear();
        affectedSubsets.addAll(subsets);
        affectedIdentifiers.clear();
        affectedIdentifiers.addAll(identifiers);
        status = Status.AUTHORIZED;
        nextAttemptAt = Instant.now();
        lastError = null;
    }

    public void attempted() {
        attempts++;
    }

    public void retry(String error) {
        lastError = error;
        nextAttemptAt = Instant.now().plusSeconds(60);
    }

    public void block(String error) {
        status = Status.BLOCKED;
        lastError = error;
        nextAttemptAt = null;
    }

    public void complete(Instant at) {
        status = Status.COMPLETED;
        completedAt = at;
        nextAttemptAt = null;
        lastError = null;
    }
}
