package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.cache.DatabaseCacheRepository;
import at.ac.tuwien.ifs.dbrepo.core.api.database.PublishDatabaseDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.DatabasePublicationDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.PublicationState;
import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.*;
import at.ac.tuwien.ifs.dbrepo.core.exception.*;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationSites;
import at.ac.tuwien.ifs.dbrepo.gateway.SearchServiceGateway;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class DatabasePublicationService {
    private final ReplicaTopologyGuard topology;
    private final EntityManager entities;
    private final DatabaseCacheRepository cache;
    private final SearchServiceGateway search;

    @Value("${dbrepo.baseUrl:http://localhost}")
    private String baseUrl;

    @Transactional(rollbackFor = Exception.class)
    public Database publish(UUID id, String username, PublishDatabaseDto metadata)
            throws DatabaseNotFoundException, SearchServiceException, SearchServiceConnectionException {
        final Database database = topology.lock(id);
        if (!database.getOwnedBy().equals(username) || ReplicationSites.isReplica(database.getCreationLocation(), baseUrl)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the owner at the original site may publish");
        }
        if (database.getPublicationState() == PublicationState.PUBLISHED) {
            return database;
        }
        if (!database.isDraft() || database.getRecordUrl() != null || database.getFirstPublishedAt() != null
                || database.getInternalName() == null || database.getInternalName().isBlank()
                || database.getIsPublic() || database.getIsSchemaPublic()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A provisioned private draft is required");
        }
        final UUID record = UUID.randomUUID();
        install(database, new DatabasePublicationDto(record, Instant.now().truncatedTo(ChronoUnit.MICROS),
                recordUrl(baseUrl, record), metadata));
        return database;
    }

    private static String recordUrl(String site, UUID id) {
        if (site == null || !site.regionMatches(true, 0, "https://", 0, 8)
                || ReplicationSites.isReplica(site, site) || URI.create(site).getHost() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Configure an HTTPS site URL before publication");
        }
        return ReplicationSites.stripTrailingSlashes(site) + "/pid/" + id;
    }

    public static void requirePrivateDraft(Database database, Boolean data, Boolean schema) {
        if (database.isDraft() && (Boolean.TRUE.equals(data) || Boolean.TRUE.equals(schema))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Publish the database before changing public access");
        }
    }

    public static DatabasePublicationDto snapshot(Database database) {
        if (database.getPublicationState() != PublicationState.PUBLISHED) return null;
        final Identifier record = database.getIdentifiers().stream().filter(i -> i.getRecordUrl() != null)
                .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Missing publication record"));
        return new DatabasePublicationDto(record.getId(), database.getFirstPublishedAt(), database.getRecordUrl(),
                new PublishDatabaseDto(record.getTitles().get(0).getTitle(), record.getCreators().get(0).getCreatorName(),
                        record.getPublisher()));
    }

    public static void verifyReplay(Database database, DatabasePublicationDto incoming) {
        if (incoming != null && !incoming.equals(snapshot(database))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Conflicting publication record");
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void receive(Database database, DatabasePublicationDto incoming)
            throws DatabaseNotFoundException, SearchServiceException, SearchServiceConnectionException {
        if (database.getPublicationState() == PublicationState.PUBLISHED) {
            verifyReplay(database, incoming);
            return;
        }
        if (database.getPublicationState() != PublicationState.LEGACY_REVIEW
                || !ReplicationSites.isReplica(database.getCreationLocation(), baseUrl)
                || !recordUrl(database.getCreationLocation(), incoming.id()).equals(incoming.recordUrl())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Invalid publication origin");
        }
        install(database, incoming);
    }

    private void install(Database database, DatabasePublicationDto publication)
            throws DatabaseNotFoundException, SearchServiceException, SearchServiceConnectionException {
        // Persist a local resolver record without calling a DOI provider. Never merge an incoming UUID.
        final Identifier record = new Identifier();
        record.setId(publication.id());
        record.setDatabase(database);
        record.setOwnedBy(database.getOwnedBy());
        record.setStatus(IdentifierStatusType.PUBLISHED);
        record.setType(IdentifierType.DATABASE);
        record.setPublisher(publication.metadata().publisher());
        final var date = publication.publishedAt().atZone(ZoneOffset.UTC);
        record.setPublicationYear(date.getYear());
        record.setPublicationMonth(date.getMonthValue());
        record.setPublicationDay(date.getDayOfMonth());
        record.getTitles().add(IdentifierTitle.builder().ordinalPosition(1).identifier(record)
                .title(publication.metadata().title()).build());
        record.getCreators().add(Creator.builder().ordinalPosition(1).identifier(record)
                .creatorName(publication.metadata().creator()).build());
        // Ordinary merges, including stale edits, cannot overwrite the three non-updatable fields.
        // Transition them together while holding the primary lock or creating a new replica.
        int updated = entities.createQuery("""
                        update Database d set d.publicationState = :published,
                            d.firstPublishedAt = :instant, d.recordUrl = :url
                        where d.id = :id and d.publicationState = :expected
                            and d.firstPublishedAt is null and d.recordUrl is null
                        """)
                .setParameter("id", database.getId())
                .setParameter("expected", database.getPublicationState())
                .setParameter("published", PublicationState.PUBLISHED)
                .setParameter("instant", publication.publishedAt())
                .setParameter("url", publication.recordUrl())
                .executeUpdate();
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Publication state changed");
        }
        database.getIdentifiers().add(record);
        database.setPublicationState(PublicationState.PUBLISHED);
        database.setFirstPublishedAt(publication.publishedAt());
        database.setRecordUrl(publication.recordUrl());
        entities.persist(record);
        entities.flush();
        cache.deleteById(database.getId());
        search.update(database);
    }
}
