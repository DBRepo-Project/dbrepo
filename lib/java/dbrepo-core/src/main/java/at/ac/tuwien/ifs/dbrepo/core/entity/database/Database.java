package at.ac.tuwien.ifs.dbrepo.core.entity.database;

import at.ac.tuwien.ifs.dbrepo.core.entity.container.Container;
import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.Identifier;
import com.fasterxml.jackson.annotation.JsonFormat;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.Where;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.io.Serializable;
import java.time.Instant;
import java.util.LinkedList;
import java.util.List;
import java.util.UUID;

@Data
@Entity
@Builder(toBuilder = true)
@ToString
@AllArgsConstructor
@NoArgsConstructor
@EqualsAndHashCode
@EntityListeners(AuditingEntityListener.class)
@jakarta.persistence.Table(name = "mdb_databases", uniqueConstraints = {
        @UniqueConstraint(columnNames = {"cid", "internalName"})
})
@NamedQueries({
        @NamedQuery(name = "Database.findAllDesc", query = "select distinct d from Database d order by d.created desc"),
        @NamedQuery(name = "Database.findAllByInternalNameDesc", query = "select distinct d from Database d where d.internalName = ?1 order by d.created desc"),
        @NamedQuery(name = "Database.findAllAtLestReadAccessDesc", query = "select distinct d from Database d where exists(select 1 from DatabaseAccess a where a.username = ?1 and a.hdbid = d.id) order by d.created desc"),
        @NamedQuery(name = "Database.findAllPublicOrSchemaPublicDesc", query = "select distinct d from Database d where d.isPublic = true or d.isSchemaPublic = true order by d.created desc"),
        @NamedQuery(name = "Database.findAllPublicOrSchemaPublicOrReadAccessDesc", query = "select distinct d from Database d where d.isPublic = true or d.isSchemaPublic = true or exists(select 1 from DatabaseAccess a where a.username = ?1 and a.hdbid = d.id) order by d.created desc"),
        @NamedQuery(name = "Database.findAllPublicOrSchemaPublicOrReadAccessByInternalNameDesc", query = "select distinct d from Database d where (d.isPublic = true or d.isSchemaPublic = true) and d.internalName = ?2 or exists(select 1 from DatabaseAccess a where a.username = ?1 and a.hdbid = d.id) order by d.created desc"),
        @NamedQuery(name = "Database.findAllPublicOrSchemaPublicByInternalNameDesc", query = "select distinct d from Database d where (d.isPublic = true or d.isSchemaPublic = true) and d.internalName = ?1 order by d.created desc"),
})
public class Database implements Serializable {

    @Id
    @JdbcTypeCode(java.sql.Types.VARCHAR)
    @Column(columnDefinition = "VARCHAR(36)")
    private UUID id;

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "publication_state", updatable = false, nullable = false, length = 32)
    private PublicationState publicationState = PublicationState.LEGACY_REVIEW;

    @Column(name = "first_published_at", updatable = false)
    private Instant firstPublishedAt;

    @Column(name = "record_url", updatable = false, length = 512, unique = true)
    private String recordUrl;

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isDraft() {
        return publicationState == PublicationState.DRAFT;
    }

    @Column(name = "grafana_dashboard_uid")
    private String dashboardUid;

    @Column(name = "owned_by", columnDefinition = "VARCHAR(255)", nullable = false)
    private String ownedBy;

    @Column(columnDefinition = "VARCHAR(36)", nullable = false)
    private UUID cid;

    @ToString.Exclude
    @ManyToOne(fetch = FetchType.LAZY, cascade = CascadeType.MERGE)
    @JoinColumns({
            @JoinColumn(name = "cid", referencedColumnName = "id", insertable = false, updatable = false)
    })
    private Container container;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String internalName;

    @Column(name = "exchange_name", nullable = false, updatable = false)
    private String exchangeName;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(columnDefinition = "VARCHAR(255)", nullable = false)
    private String contactPerson;

    @OneToMany(fetch = FetchType.LAZY, cascade = {CascadeType.MERGE}, mappedBy = "database")
    @Where(clause = "identifier_type='DATABASE'")
    @OrderBy("created DESC")
    private List<Identifier> identifiers = new LinkedList<>();

    @OneToMany(fetch = FetchType.LAZY, cascade = {CascadeType.MERGE}, mappedBy = "database")
    @Where(clause = "identifier_type='SUBSET'")
    @OrderBy("created DESC")
    private List<Identifier> subsets = new LinkedList<>();

    @OrderBy("created DESC")
    @OneToMany(fetch = FetchType.LAZY, cascade = {CascadeType.ALL, CascadeType.PERSIST}, mappedBy = "database", orphanRemoval = true)
    private List<at.ac.tuwien.ifs.dbrepo.core.entity.database.table.Table> tables = new LinkedList<>();

    @OrderBy("created DESC")
    @OneToMany(fetch = FetchType.LAZY, cascade = {CascadeType.ALL, CascadeType.PERSIST}, mappedBy = "database", orphanRemoval = true)
    private List<View> views = new LinkedList<>();

    @OneToMany(fetch = FetchType.LAZY, cascade = {CascadeType.ALL, CascadeType.PERSIST}, mappedBy = "database", orphanRemoval = true)
    private List<DatabaseAccess> accesses = new LinkedList<>();

    @Column(nullable = false, columnDefinition = "boolean default true")
    private Boolean isPublic;

    @Column(nullable = false, columnDefinition = "boolean default true")
    private Boolean isSchemaPublic;

    @Column(nullable = false, columnDefinition = "boolean default true")
    private Boolean isDashboardEnabled;

    @Column(name = "replica_private", nullable = false, columnDefinition = "boolean default false")
    private boolean replicaPrivate;

    @Column(name = "creation_location")
    private String creationLocation;

    @Column(name = "origin_owner_site")
    private String originOwnerSite;

    @Column(name = "origin_owner_issuer")
    private String originOwnerIssuer;

    @Column(name = "origin_owner_subject")
    private String originOwnerSubject;

    @Column(name = "origin_owner_username")
    private String originOwnerUsername;

    @Enumerated(EnumType.STRING)
    @Column(name = "replication_access_status", length = 32)
    private ReplicationAccessStatus replicationAccessStatus;

    @Column(name = "replication_local_username")
    private String replicationLocalUsername;

    @Lob
    @Basic(fetch = FetchType.LAZY)
    @Column(columnDefinition = "LONGBLOB")
    private byte[] image;

    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(
            name = "mdb_databases_replica_urls",
            joinColumns = @JoinColumn(name = "database_id")
    )
    private List<ReplicaLocation> replicaUrls = new LinkedList<>();

    @EqualsAndHashCode.Exclude
    @CreatedDate
    @Column(nullable = false, updatable = false, columnDefinition = "TIMESTAMP default NOW()")
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSXXX", timezone = "UTC")
    private Instant created;

    @EqualsAndHashCode.Exclude
    @LastModifiedDate
    @Column(columnDefinition = "TIMESTAMP")
    private Instant lastModified;

    @PrePersist
    public void prePersist() {
        if (this.id == null) {
            this.id = UUID.randomUUID();
        }
    }

}
