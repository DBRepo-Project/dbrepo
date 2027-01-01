package at.ac.tuwien.ifs.dbrepo.service.impl;

import at.ac.tuwien.ifs.dbrepo.cache.DatabaseCacheRepository;
import at.ac.tuwien.ifs.dbrepo.config.MetadataConfig;
import at.ac.tuwien.ifs.dbrepo.core.api.database.query.QueryDto;
import at.ac.tuwien.ifs.dbrepo.core.api.identifier.BibliographyTypeDto;
import at.ac.tuwien.ifs.dbrepo.core.api.identifier.CreateIdentifierDto;
import at.ac.tuwien.ifs.dbrepo.core.api.identifier.IdentifierSaveDto;
import at.ac.tuwien.ifs.dbrepo.core.api.identifier.IdentifierTypeDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.LanguageType;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.View;
import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.Identifier;
import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.IdentifierStatusType;
import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.IdentifierTitle;
import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.IdentifierType;
import at.ac.tuwien.ifs.dbrepo.core.exception.*;
import at.ac.tuwien.ifs.dbrepo.core.mapper.MetadataMapper;
import at.ac.tuwien.ifs.dbrepo.gateway.DataServiceGateway;
import at.ac.tuwien.ifs.dbrepo.gateway.SearchServiceGateway;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.IdentifierRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TablePurgeJobRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob.Status;
import at.ac.tuwien.ifs.dbrepo.metadata.TableRepository;
import at.ac.tuwien.ifs.dbrepo.service.IdentifierService;
import at.ac.tuwien.ifs.dbrepo.service.ViewService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.IOUtils;
import org.springframework.core.io.InputStreamResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;
import org.thymeleaf.exceptions.TemplateInputException;

import java.nio.charset.Charset;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;

@Slf4j
@Service
public class IdentifierServiceImpl implements IdentifierService {

    private final TableRepository tableRepository;
    private final TablePurgeJobRepository purgeJobs;
    private final DatabaseRepository databaseRepository;
    private final ViewService viewService;
    private final MetadataConfig metadataConfig;
    private final MetadataMapper metadataMapper;
    private final TemplateEngine templateEngine;
    private final DataServiceGateway dataServiceGateway;
    private final IdentifierRepository identifierRepository;
    private final SearchServiceGateway searchServiceGateway;
    private final DatabaseCacheRepository databaseCacheRepository;


    public IdentifierServiceImpl(ViewService viewService, TemplateEngine templateEngine, MetadataMapper metadataMapper,
                                 MetadataConfig metadataConfig, DataServiceGateway dataServiceGateway,
                                 IdentifierRepository identifierRepository, SearchServiceGateway searchServiceGateway,
                                 DatabaseCacheRepository databaseCacheRepository, TableRepository tableRepository,
                                 TablePurgeJobRepository purgeJobs, DatabaseRepository databaseRepository) {
        this.tableRepository = tableRepository;
        this.purgeJobs = purgeJobs;
        this.databaseRepository = databaseRepository;
        this.viewService = viewService;
        this.metadataConfig = metadataConfig;
        this.metadataMapper = metadataMapper;
        this.templateEngine = templateEngine;
        this.dataServiceGateway = dataServiceGateway;
        this.identifierRepository = identifierRepository;
        this.searchServiceGateway = searchServiceGateway;
        this.databaseCacheRepository = databaseCacheRepository;
    }

    @Override
    @Transactional(readOnly = true)
    public List<Identifier> findAll() {
        return identifierRepository.findAll();
    }

    @Override
    @Transactional
    public void markDataUnavailable(UUID databaseId, Collection<UUID> identifierIds, Instant at) {
        Objects.requireNonNull(at);
        if (identifierIds.isEmpty()) return;
        for (Identifier identifier : identifierRepository.lockPublished(databaseId, identifierIds)) {
            if (identifier.getDataUnavailableAt() == null) {
                identifier.setDataUnavailableAt(at);
            }
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                databaseCacheRepository.deleteById(databaseId);
            }
        });
    }

    @Override
    public List<Identifier> findAll(UUID databaseId) {
        return identifierRepository.findByDatabaseId(databaseId);
    }

    @Override
    @Transactional(readOnly = true)
    public Identifier find(UUID identifierId) throws IdentifierNotFoundException {
        final Optional<Identifier> optional = identifierRepository.findById(identifierId);
        if (optional.isEmpty()) {
            log.error("Failed to find identifier with id: {}", identifierId);
            throw new IdentifierNotFoundException("Failed to find identifier with id: " + identifierId);
        }
        return optional.get();
    }

    @Override
    @Transactional(readOnly = true)
    public Identifier findByDoi(String doi) throws IdentifierNotFoundException {
        final Optional<Identifier> optional = identifierRepository.findByDoi(doi);
        if (optional.isEmpty()) {
            log.error("Failed to find identifier with doi {}: not existing", doi);
            throw new IdentifierNotFoundException("Failed to find identifier with doi " + doi + ": not existing");
        }
        return optional.get();
    }

    @Override
    @Transactional(readOnly = true)
    public List<Identifier> findByDatabaseIdAndQueryId(UUID databaseId, UUID queryId) {
        return identifierRepository.findByDatabaseIdAndQueryId(databaseId, queryId);
    }

    @Override
    public List<Identifier> findAllDatabaseIdentifiers() {
        return identifierRepository.findAllDatabaseIdentifiers();
    }

    @Override
    public List<Identifier> findAllSubsetIdentifiers() {
        return identifierRepository.findAllSubsetIdentifiers();
    }

    @Override
    @Transactional(readOnly = true)
    public List<Identifier> findAll(IdentifierTypeDto type, UUID databaseId, UUID queryId, UUID viewId, UUID tableId) {
        final List<Identifier> identifiers = this.identifierRepository.findAll();
        log.trace("found {} identifiers before applying filter(s)", identifiers.size());
        Stream<Identifier> stream = identifiers.stream();
        if (type != null) {
            log.trace("filter by type: {}", type);
            stream = stream.filter(i -> Objects.nonNull(i.getType()))
                    .filter(i -> i.getType().equals(metadataMapper.identifierTypeDtoToIdentifierType(type)));
        }
        if (databaseId != null) {
            log.trace("filter by database id: {}", databaseId);
            stream = stream.filter(i -> Objects.nonNull(i.getDatabase().getId()))
                    .filter(i -> databaseId.equals(i.getDatabase().getId()));
        }
        if (queryId != null) {
            log.trace("filter by query id: {}", queryId);
            stream = stream.filter(i -> Objects.nonNull(i.getQueryId()))
                    .filter(i -> i.getQueryId().equals(queryId));
        }
        if (viewId != null) {
            log.trace("filter by view id: {}", viewId);
            stream = stream.filter(i -> Objects.nonNull(i.getViewId()))
                    .filter(i -> i.getViewId().equals(viewId));
        }
        if (tableId != null) {
            log.trace("filter by table id: {}", tableId);
            stream = stream.filter(i -> Objects.nonNull(i.getTableId()))
                    .filter(i -> i.getTableId().equals(tableId));
        }
        return stream.toList();
    }

    /** Holds the same resource lock as purge submission until the citation transaction commits. */
    void validateCitationTarget(Database database, IdentifierType type, UUID tableId, UUID queryId) throws MalformedException {
        if (database.isDraft()) {
            throw new MalformedException("Publish the parent database before creating citations");
        }
        if (type == IdentifierType.TABLE) {
            if (tableId == null) throw new MalformedException("A table citation requires a table ID");
            final var table = tableRepository.lockForPurge(tableId)
                    .orElseThrow(() -> new MalformedException("Citation table does not exist"));
            if (!database.getId().equals(table.getTdbid())) {
                throw new MalformedException("Citation table belongs to a different database");
            }
            if (purgeJobs.lockByTableId(tableId).filter(job -> job.getStatus() != Status.BLOCKED).isPresent()) {
                throw new MalformedException("A purge has been requested for this citation's table");
            }
        } else {
            databaseRepository.findForUpdateById(database.getId())
                    .orElseThrow(() -> new MalformedException("Citation database does not exist"));
            if (!purgeJobs.lockBlockingCitation(database.getId(), queryId).isEmpty()) {
                throw new MalformedException("A pending or completed purge affects this citation");
            }
        }
    }

    /** Both the local and DOI paths must pass the same checks before publication. */
    Identifier preparePublication(Identifier identifier) throws MalformedException {
        validateCitationTarget(identifier.getDatabase(), identifier.getType(), identifier.getTableId(), identifier.getQueryId());
        if (identifier.getRecordUrl() != null) return identifier;
        if (identifier.getType() != IdentifierType.SUBSET) return null;
        if (identifier.getStatus() == IdentifierStatusType.PUBLISHED) return identifier;
        if (identifier.getQueryId() == null || identifier.getQuery() == null || identifier.getQuery().isBlank()
                || identifier.getExecution() == null || identifier.getResultNumber() == null
                || identifier.getResultHash() == null || !identifier.getResultHash().startsWith("v2:")) {
            throw new MalformedException("A saved query with a verifiable historical result is required");
        }
        // The query store keys the UUID on SQL, result, execution context and origin.
        // Lock matching rows as well as the parent to see the last committed publisher.
        final var records = identifierRepository.lockSubsetCitations(identifier.getDatabase().getId(), identifier.getQueryId());
        for (var record : records) {
            if (record.getStatus() == IdentifierStatusType.PUBLISHED
                    && record.getDataUnavailableAt() == null && identifier.getQuery().equals(record.getQuery())
                    && identifier.getResultHash().equals(record.getResultHash())
                    && identifier.getResultNumber().equals(record.getResultNumber())) {
                return record;
            }
        }
        dataServiceGateway.verifySubset(identifier.getDatabase().getId(), identifier.getQueryId(),
                identifier.getResultHash(), identifier.getResultNumber());
        return null;
    }

    @Override
    @Transactional
    public Identifier publish(Identifier identifier) throws SearchServiceException, DatabaseNotFoundException,
            SearchServiceConnectionException, MalformedException {
        final Identifier existing = preparePublication(identifier);
        if (existing != null) return existing;
        /* publish identifier */
        identifier.setStatus(IdentifierStatusType.PUBLISHED);
        identifier = identifierRepository.save(identifier);
        /* update cache */
        databaseCacheRepository.deleteById(identifier.getDatabase().getId());
        /* update in search service */
        searchServiceGateway.update(identifier.getDatabase());
        log.atInfo()
                .setMessage("Published identifier")
                .addKeyValue("id", identifier.getId())
                .log();
        return identifier;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Identifier save(Database database, String ownedBy, IdentifierSaveDto data) throws SearchServiceException,
            DataServiceException, QueryNotFoundException, DataServiceConnectionException, DatabaseNotFoundException,
            SearchServiceConnectionException, IdentifierNotFoundException, ViewNotFoundException, MalformedException {
        final IdentifierRepository.Identity existing = identifierRepository.findIdentityById(data.getId())
                .orElseThrow(() -> new IdentifierNotFoundException("Identifier does not exist: " + data.getId()));
        if (database.getRecordUrl() != null && database.getRecordUrl().endsWith("/pid/" + data.getId())) {
            throw new MalformedException("The original publication record is immutable");
        }
        if (!existing.getDatabaseId().equals(database.getId())) {
            throw new MalformedException("Identifier database cannot be changed");
        }
        if (existing.getTableId() != null && !existing.getTableId().equals(data.getTableId())) {
            validateCitationTarget(database, IdentifierType.TABLE, existing.getTableId(), null);
        }
        if (existing.getQueryId() != null && !existing.getQueryId().equals(data.getQueryId())) {
            validateCitationTarget(database, IdentifierType.SUBSET, null, existing.getQueryId());
        }
        if (existing.getDataUnavailableAt() != null) {
            throw new MalformedException("A citation to permanently unavailable data must remain published");
        }
        if (data.getDoi() != null && !data.getDoi().equals(existing.getDoi())) {
            throw new MalformedException("Identifier DOI cannot be changed through a metadata update");
        }
        final Identifier identifier = metadataMapper.identifierSaveDtoToIdentifier(data);
        identifier.setDoi(existing.getDoi());
        identifier.setDataCiteRepository(existing.getDataCiteRepository());
        setAdditionalMetadata(database, identifier, ownedBy);
        /* save identifier in metadata database */
        final Identifier entity = identifierRepository.save(identifier);
        searchServiceGateway.update(identifier.getDatabase());
        return entity;
    }

    private void setAdditionalMetadata(Database database, Identifier identifier, String ownedBy) throws DataServiceException,
            QueryNotFoundException, DataServiceConnectionException, ViewNotFoundException, MalformedException {
        validateCitationTarget(database, identifier.getType(), identifier.getTableId(), identifier.getQueryId());
        identifier.setDatabase(database);
        identifier.setOwnedBy(ownedBy);
        identifier.setStatus(IdentifierStatusType.DRAFT);
        if (identifier.getType().equals(IdentifierType.SUBSET)) {
            log.debug("set additional metadata for subset: {}", identifier.getQueryId());
            final QueryDto query = dataServiceGateway.findQuery(identifier.getDatabase().getId(), identifier.getQueryId());
            identifier.setQuery(query.getQuery());
            identifier.setQueryId(query.getId());
            identifier.setQueryNormalized(query.getQueryNormalized());
            identifier.setQueryHash(query.getQueryHash());
            identifier.setExecution(query.getExecution());
            identifier.setResultNumber(query.getResultNumber());
            identifier.setResultHash(query.getResultHash());
        } else if (identifier.getType().equals(IdentifierType.VIEW)) {
            log.debug("set additional metadata for view: {}", identifier.getViewId());
            final View view = viewService.findById(identifier.getDatabase(), identifier.getViewId());
            identifier.setViewId(view.getId());
            identifier.setQuery(view.getQuery());
            identifier.setQueryNormalized(view.getQuery());
            identifier.setQueryHash(view.getQueryHash());
        }
    }

    @Override
    @Transactional
    public Identifier create(Database database, String ownedBy, CreateIdentifierDto data) throws SearchServiceException,
            DataServiceException, QueryNotFoundException, DataServiceConnectionException, DatabaseNotFoundException,
            SearchServiceConnectionException, ViewNotFoundException, MalformedException {
        final Identifier identifier = metadataMapper.identifierSaveDtoToIdentifier(metadataMapper.createIdentifierDtoToIdentifierSaveDto(data));
        setAdditionalMetadata(database, identifier, ownedBy);
        /* save identifier in metadata database */
        final Identifier entity = identifierRepository.save(identifier);
        /* update cache */
        databaseCacheRepository.deleteById(identifier.getDatabase().getId());
        /* update in search database */
        searchServiceGateway.update(identifier.getDatabase());
        return entity;
    }

    @Override
    @Transactional(readOnly = true)
    public InputStreamResource exportMetadata(Identifier identifier) {
        /* context */
        final Context context = new Context();
        context.setVariable("identifier", identifier);
        context.setVariable("identifierType", identifier.getDoi() != null ? "DOI" : "OAI");
        context.setVariable("pid", identifier.getDoi() != null ? ("doi:" + identifier.getDoi()) : identifier.getId());
        context.setVariable("datestamp", metadataMapper.instantToDatestamp(identifier.getCreated()));
        /* map */
        final String template = identifier.hasDataCiteRegistration() ? "record_oai_datacite.xml" : "record_oai_dc.xml";
        final String body = templateEngine.process(template, context)
                .replaceAll("\\s+", " ");
        return new InputStreamResource(IOUtils.toInputStream(body, Charset.defaultCharset()));
    }

    @Override
    @Transactional(readOnly = true)
    public String exportBibliography(Identifier identifier, BibliographyTypeDto style) throws MalformedException {
        /* context */
        final Context context = new Context();
        context.setVariable("identifier", identifier);
        context.setVariable("identifierType", identifier.getDoi() != null ? "doi" : "url");
        context.setVariable("title", preferTitle(identifier.getTitles()));
        context.setVariable("keyword", identifier.getDoi() != null ? "doi" : "howpublished");
        context.setVariable("urlOrDoi", identifier.getDoi() != null ? identifier.getDoi() : ("\\url{" + metadataConfig.getPidBase() + identifier.getId() + "}"));
        context.setVariable("url", identifier.getDoi() != null ? ("https://doi.org/" + identifier.getDoi()) : (metadataConfig.getPidBase() + identifier.getId()));
        /* map */
        final String template = "cite_" + style.name().toLowerCase() + ".txt";
        final String body;
        try {
            body = templateEngine.process(template, context);
        } catch (TemplateInputException e) {
            log.error("Failed export bibliography: template error: {}", e.getMessage());
            throw new MalformedException("Failed export bibliography: template error: " + e.getMessage(), e);
        }
        log.trace("mapped bibliography {}", body);
        return body;
    }

    @Override
    @Transactional
    public void delete(Identifier identifier) throws DatabaseNotFoundException, SearchServiceException,
            SearchServiceConnectionException {
        final Database database = identifier.getDatabase();
        final UUID id = identifier.getId();
        switch (identifier.getType()) {
            case DATABASE -> database.getIdentifiers().removeIf(item -> id.equals(item.getId()));
            case SUBSET -> database.getSubsets().removeIf(item -> id.equals(item.getId()));
            case TABLE -> database.getTables().stream()
                    .filter(table -> table.getId().equals(identifier.getTableId()))
                    .findFirst()
                    .ifPresent(table -> table.getIdentifiers().removeIf(item -> id.equals(item.getId())));
            case VIEW -> database.getViews().stream()
                    .filter(view -> view.getId().equals(identifier.getViewId()))
                    .findFirst()
                    .ifPresent(view -> view.getIdentifiers().removeIf(item -> id.equals(item.getId())));
        }
        identifierRepository.deleteById(id);
        databaseCacheRepository.deleteById(database.getId());
        searchServiceGateway.update(database);
        log.atInfo()
                .setMessage("Deleted identifier")
                .addKeyValue("id", identifier.getId())
                .log();
    }

    public IdentifierTitle preferTitle(List<IdentifierTitle> titles) {
        final Optional<IdentifierTitle> optional = titles.stream()
                .filter(t -> Objects.nonNull(t.getLanguage()))
                .filter(t -> t.getLanguage().equals(LanguageType.EN))
                .findFirst();
        return optional.orElseGet(() -> titles.get(0));
    }

}
