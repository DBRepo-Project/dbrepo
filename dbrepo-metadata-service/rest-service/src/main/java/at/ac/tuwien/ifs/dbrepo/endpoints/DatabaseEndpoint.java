package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.core.api.database.*;
import at.ac.tuwien.ifs.dbrepo.core.api.grafana.CreateDashboardResponseDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.DatabaseNotificationDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.ReplicationAccessDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.ReplicationAccessMappingDto;
import at.ac.tuwien.ifs.dbrepo.core.api.user.UserAttributesDto;
import at.ac.tuwien.ifs.dbrepo.core.api.user.UserDto;
import at.ac.tuwien.ifs.dbrepo.core.api.identifier.IdentifierStatusTypeDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.container.Container;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.exception.*;
import at.ac.tuwien.ifs.dbrepo.core.mapper.MetadataMapper;
import at.ac.tuwien.ifs.dbrepo.core.storage.UploadMetadata;
import at.ac.tuwien.ifs.dbrepo.service.*;
import at.ac.tuwien.ifs.dbrepo.utils.AuthUtil;
import io.micrometer.observation.annotation.Observed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.UUID;

@Slf4j
@RestController
@CrossOrigin(origins = "*")
@RequestMapping(path = "/api/v1/database")
public class DatabaseEndpoint extends RestEndpoint {

    private final UserService userService;
    private final MetadataMapper metadataMapper;
    private final StorageService storageService;
    private final DatabaseService databaseService;
    private final ContainerService containerService;
    private final DashboardService dashboardService;
    private final DatabasePublicationService publicationService;
    private final ReplicationAccessService replicationAccessService;

    @Value("${dbrepo.baseUrl:http://localhost}")
    private String baseUrl;

    @Value("${dbrepo.replication.username}")
    private String replicationUsername;

    @Value("${dbrepo.replication.password}")
    private String replicationPassword;

    @Autowired
    public DatabaseEndpoint(UserService userService, MetadataMapper metadataMapper, StorageService storageService,
                            DatabaseService databaseService, ContainerService containerService,
                            DashboardService dashboardService, DatabasePublicationService publicationService,
                            ReplicationAccessService replicationAccessService) {
        this.userService = userService;
        this.metadataMapper = metadataMapper;
        this.storageService = storageService;
        this.databaseService = databaseService;
        this.containerService = containerService;
        this.dashboardService = dashboardService;
        this.publicationService = publicationService;
        this.replicationAccessService = replicationAccessService;
    }

    @RequestMapping(method = {RequestMethod.GET, RequestMethod.HEAD})
    @Transactional(readOnly = true)
    @Observed(name = "dbrepo_database_findall")
    @Operation(summary = "List databases",
            description = "Lists all databases in the metadata database. Requests with HTTP method **GET** return the list of databases, requests with HTTP method **HEAD** only the number in the `X-Count` header.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "List of databases",
                    headers = {@Header(name = "X-Count", description = "Number of databases", schema = @Schema(implementation = Long.class), required = true),
                            @Header(name = "Access-Control-Expose-Headers", description = "Expose `X-Count` custom header", schema = @Schema(implementation = String.class), required = true)},
                    content = {@Content(
                            mediaType = "application/json",
                            array = @ArraySchema(schema = @Schema(implementation = DatabaseBriefDto.class)))}),
    })
    public ResponseEntity<List<DatabaseBriefDto>> list(@RequestParam(name = "internal_name", required = false) String internalName,
                                                       Principal principal) {
        log.debug("endpoint list databases, internalName={}", internalName);
        final List<Database> databases;
        if (principal != null) {
            if (internalName != null) {
                if (AuthUtil.isSystem(principal)) {
                    log.debug("filter request to contain only databases that match internal name: {}", internalName);
                    databases = databaseService.findByInternalName(internalName);
                } else {
                    log.debug("filter request to contain only public databases or where user with username {} has at least read access that match internal name: {}", AuthUtil.getUsername(principal), internalName);
                    databases = databaseService.findAllPublicOrSchemaPublicOrReadAccessByInternalName(AuthUtil.getUsername(principal), internalName);
                }
            } else {
                if (AuthUtil.isSystem(principal)) {
                    databases = databaseService.findAll();
                } else {
                    log.debug("filter request to contain only databases where user with username {} has at least read access", AuthUtil.getUsername(principal));
                    databases = databaseService.findAllPublicOrSchemaPublicOrReadAccess(AuthUtil.getUsername(principal));
                }
            }
        } else {
            if (internalName != null) {
                log.debug("filter request to contain only public databases that match internal name: {}", internalName);
                databases = databaseService.findAllPublicOrSchemaPublicByInternalName(internalName);
            } else {
                log.debug("filter request to contain only public databases");
                databases = databaseService.findAllPublicOrSchemaPublic();
            }
        }
        final HttpHeaders headers = new HttpHeaders();
        headers.set("X-Count", "" + databases.size());
        headers.set("Access-Control-Expose-Headers", "X-Count");
        return ResponseEntity.status(HttpStatus.OK)
                .headers(headers)
                .body(databases.stream()
                        .map(database -> filterBrief(metadataMapper.databaseToDatabaseBriefDto(database), principal))
                        .toList());
    }

    @GetMapping("/batch")
    @Transactional(readOnly = true)
    @Observed(name = "dbrepo_database_batch")
    @Operation(summary = "Find current database metadata in a batch",
            description = "Accepts 1 to 100 database IDs. Duplicate IDs are read once; missing or inaccessible databases are omitted.")
    public ResponseEntity<List<DatabaseDto>> findBatch(@RequestParam("id") List<UUID> ids, Principal principal) {
        if (ids == null || ids.isEmpty() || ids.size() > 100 || ids.stream().anyMatch(Objects::isNull)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provide 1 to 100 database IDs");
        }
        final List<DatabaseDto> result = new ArrayList<>();
        for (UUID id : new LinkedHashSet<>(ids)) {
            try {
                result.add(findById(id, principal, false).getBody());
            } catch (DatabaseNotFoundException | NotAllowedException ignored) {
                // Use the same authorization as a single read without revealing excluded databases.
            }
        }
        return ResponseEntity.ok(result);
    }

    private DatabaseBriefDto filterBrief(DatabaseBriefDto dto, Principal principal) {
        if (!AuthUtil.isSystem(principal) && dto.getIdentifiers() != null) {
            final String username = principal == null ? null : AuthUtil.getUsername(principal);
            dto.setIdentifiers(dto.getIdentifiers().stream().filter(identifier ->
                    IdentifierStatusTypeDto.PUBLISHED.equals(identifier.getStatus()) ||
                            (IdentifierStatusTypeDto.DRAFT.equals(identifier.getStatus()) && username != null &&
                                    username.equals(identifier.getOwnedBy()))).toList());
        }
        return dto;
    }

    @PostMapping
    @Transactional(rollbackFor = Exception.class)
    @PreAuthorize("hasAuthority('create-database')")
    @Observed(name = "dbrepo_database_create")
    @Operation(summary = "Create database",
            description = "Creates a private draft. Legacy visibility flags are ignored. Add replicas after publication. Requires roles `create-database`.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "201",
                    description = "Created a new database",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = DatabaseBriefDto.class))}),
            @ApiResponse(responseCode = "400",
                    description = "Database create query is malformed or image is not supported",
                    content = {@Content}),
            @ApiResponse(responseCode = "403",
                    description = "Database create permission is missing or grant permissions at broker service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Failed to fin container/user/database in metadata database",
                    content = {@Content}),
            @ApiResponse(responseCode = "409",
                    description = "Replica targets supplied for a draft or query store creation failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "423",
                    description = "Database quota exceeded",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Failed to save in search service",
                    content = {@Content}),
    })
    public ResponseEntity<DatabaseBriefDto> create(@Valid @RequestBody CreateDatabaseDto data,
                                                   Principal principal) throws DataServiceException,
            DataServiceConnectionException, UserNotFoundException, DatabaseNotFoundException,
            ContainerNotFoundException, SearchServiceException, SearchServiceConnectionException,
            ContainerQuotaException, DashboardServiceException, DashboardServiceConnectionException, NotAllowedException {
        log.debug("endpoint create database, data.name={}", data.getName());
        if (data.getCreationLocation() != null) {
            throw new NotAllowedException("Only replication requests may specify a creation location");
        }
        if (hasReplicaUrls(data)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Add replicas after publishing the database");
        }
        final Container container = containerService.find(data.getCid());
        if (container.getQuota() != null && container.getDatabases().size() + 1 > container.getQuota()) {
            log.error("Failed to create database: quota of {} exceeded", container.getQuota());
            throw new ContainerQuotaException("Failed to create database: quota of " + container.getQuota() + " exceeded");
        }
        final UserDto owner = userService.findByUsername(AuthUtil.getUsername(principal));
        log.debug("found user: {}", owner);
        final Database database = databaseService.create(container, data, owner);
        /* find in dashboard service */
        final CreateDashboardResponseDto dashboard = dashboardService.create(database);
        database.setDashboardUid(dashboard.getUid());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(filterBrief(metadataMapper.databaseToDatabaseBriefDto(database), principal));
    }

    @PutMapping("/{databaseId}/publish")
    @Transactional(rollbackFor = Exception.class)
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Publish database",
            description = "The owner publishes public metadata once. Data and schema access remain unchanged. "
                    + "Retries return the same evolving record. No DOI is requested.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Published database with canonical record URL"),
            @ApiResponse(responseCode = "400", description = "Missing or invalid public metadata", content = @Content),
            @ApiResponse(responseCode = "403", description = "Only the owner at the original site may publish", content = @Content),
            @ApiResponse(responseCode = "404", description = "Unknown database", content = @Content),
            @ApiResponse(responseCode = "409", description = "Not ready for publication", content = @Content),
            @ApiResponse(responseCode = "502", description = "Search connection failed", content = @Content),
            @ApiResponse(responseCode = "503", description = "Search update failed", content = @Content)
    })
    public ResponseEntity<DatabaseBriefDto> publish(@PathVariable("databaseId") UUID databaseId,
                                                    @Valid @RequestBody PublishDatabaseDto metadata,
                                                    Principal principal)
            throws DatabaseNotFoundException, SearchServiceException, SearchServiceConnectionException {
        final Database database = publicationService.publish(databaseId, AuthUtil.getUsername(principal), metadata);
        return ResponseEntity.ok(filterBrief(metadataMapper.databaseToDatabaseBriefDto(database), principal));
    }

    @PostMapping("/replicate")
    @Transactional(rollbackFor = Exception.class)
    @PreAuthorize("hasAnyAuthority('system', 'replication')")
    @Observed(name = "dbrepo_database_replicate")
    @Operation(summary = "Replicate database creation",
            description = "Creates a database from a replication notification.",
            security = {@SecurityRequirement(name = "basicAuth")},
            hidden = true)
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "Replicated database already exists",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = DatabaseBriefDto.class))}),
            @ApiResponse(responseCode = "201",
                    description = "Replicated database successfully",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = DatabaseBriefDto.class))}),
            @ApiResponse(responseCode = "400",
                    description = "Replication database payload is malformed",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Container or database could not be found",
                    content = {@Content}),
            @ApiResponse(responseCode = "423",
                    description = "Container database quota exceeded",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to downstream service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Downstream service returned an error",
                    content = {@Content})
    })
    public ResponseEntity<DatabaseBriefDto> replicate(@Valid @RequestBody DatabaseNotificationDto notification)
            throws DataServiceException, DataServiceConnectionException, DatabaseNotFoundException,
            ContainerNotFoundException, SearchServiceException, SearchServiceConnectionException,
            ContainerQuotaException, DashboardServiceException, DashboardServiceConnectionException,
            MalformedException {
        if (notification == null || notification.getCreateDatabaseDto() == null) {
            throw new MalformedException("Replication database payload is missing");
        }
        if (notification.getCreationId() == null) {
            throw new MalformedException("Replication database creation id is missing");
        }
        final Database existing = findExistingReplicatedDatabase(notification.getCreationId());
        if (existing != null) {
            DatabasePublicationService.verifyReplay(existing, notification.getPublication());
            return ResponseEntity.status(HttpStatus.OK)
                    .body(metadataMapper.databaseToDatabaseBriefDto(existing));
        }
        final CreateDatabaseDto data = notification.getCreateDatabaseDto();
        replaceLocalReplicaUrlWithCreationLocation(data);
        final Container container = containerService.find(data.getCid());
        if (container.getQuota() != null && container.getDatabases().size() + 1 > container.getQuota()) {
            log.error("Failed to replicate database: quota of {} exceeded", container.getQuota());
            throw new ContainerQuotaException("Failed to replicate database: quota of " + container.getQuota() + " exceeded");
        }
        Database database = databaseService.create(container, data, replicationUser(), notification.getCreationId());
        final CreateDashboardResponseDto dashboard = dashboardService.create(database);
        database.setDashboardUid(dashboard.getUid());
        if (notification.getPublication() != null) {
            publicationService.receive(database, notification.getPublication());
        }
        database = replicationAccessService.initialize(database, notification.getOwner());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(metadataMapper.databaseToDatabaseBriefDto(database));
    }

    private Database findExistingReplicatedDatabase(UUID creationId) {
        try {
            final LocalDatabaseIdDto localId = databaseService.findLocalDatabaseIdByReplicaDatabaseId(creationId);
            return databaseService.findById(localId.getLocalDatabaseId());
        } catch (DatabaseNotFoundException e) {
            return null;
        }
    }

    @PutMapping("/{databaseId}/metadata/table")
    @Transactional(rollbackFor = {Exception.class})
    @PreAuthorize("hasAuthority('find-database')")
    @Observed(name = "dbrepo_tables_refresh")
    @Operation(summary = "Update database table schemas",
            description = "Updates the database with id with generated metadata from tables that are not yet known to the database. Only the database owner can perform this operation. Requires role `find-database`.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "Refreshed database tables metadata",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = DatabaseBriefDto.class))}),
            @ApiResponse(responseCode = "400",
                    description = "Failed to parse payload at search service",
                    content = {@Content}),
            @ApiResponse(responseCode = "403",
                    description = "Not allowed to refresh table metadata",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Failed to find database in metadata database",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Failed to save in search service",
                    content = {@Content}),
    })
    public ResponseEntity<DatabaseBriefDto> refreshTableMetadata(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                                 Principal principal) throws DataServiceException,
            DataServiceConnectionException, DatabaseNotFoundException, SearchServiceException,
            SearchServiceConnectionException, NotAllowedException, MalformedException, TableNotFoundException {
        log.debug("endpoint refresh database metadata, databaseId={}", databaseId);
        final Database database = databaseService.findById(databaseId);
        if (!database.getOwnedBy().equals(AuthUtil.getUsername(principal))) {
            log.error("Failed to refresh database tables metadata: not owner");
            throw new NotAllowedException("Failed to refresh tables metadata: not owner");
        }
        return ResponseEntity.ok(filterBrief(metadataMapper.databaseDtoToDatabaseBriefDto(metadataMapper.databaseToDatabaseDto(
                        databaseService.updateTableMetadata(database))), principal));
    }

    @PutMapping("/{databaseId}/metadata/view")
    @Transactional(rollbackFor = {SearchServiceException.class, SearchServiceConnectionException.class, DatabaseNotFoundException.class})
    @PreAuthorize("hasAuthority('find-database')")
    @Observed(name = "dbrepo_views_refresh")
    @Operation(summary = "Update database view schemas",
            description = "Updates the database with id with generated metadata from view that are not yet known to the database. Only the database owner can perform this operation. Requires role `find-database`.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "Refreshed database views metadata",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = DatabaseBriefDto.class))}),
            @ApiResponse(responseCode = "403",
                    description = "Refresh view metadata is not permitted",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Failed to find database in metadata database",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Failed to save in search service",
                    content = {@Content}),
    })
    public ResponseEntity<DatabaseBriefDto> refreshViewMetadata(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                                Principal principal) throws DataServiceException,
            DataServiceConnectionException, DatabaseNotFoundException, SearchServiceException,
            SearchServiceConnectionException, NotAllowedException, ViewNotFoundException {
        log.debug("endpoint refresh database metadata, databaseId={}", databaseId);
        final Database database = databaseService.findById(databaseId);
        if (!database.getOwnedBy().equals(AuthUtil.getUsername(principal))) {
            log.error("Failed to refresh database views metadata: not owner");
            throw new NotAllowedException("Failed to refresh database views metadata: not owner");
        }
        return ResponseEntity.ok(filterBrief(metadataMapper.databaseDtoToDatabaseBriefDto(metadataMapper.databaseToDatabaseDto(
                        databaseService.updateViewMetadata(database))), principal));
    }

    @PutMapping("/{databaseId}/replica/privacy")
    @Transactional(rollbackFor = Exception.class)
    @PreAuthorize("hasAnyAuthority('modify-database-visibility', 'system')")
    @Operation(summary = "Make a local replica and its present and future tables and views private")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Local replica is private", content = @Content),
            @ApiResponse(responseCode = "403", description = "Caller cannot restrict this database", content = @Content),
            @ApiResponse(responseCode = "404", description = "Database does not exist", content = @Content),
            @ApiResponse(responseCode = "502", description = "Search or dashboard service is unreachable", content = @Content),
            @ApiResponse(responseCode = "503", description = "Search or dashboard update failed", content = @Content)
    })
    public ResponseEntity<Void> restrictReplica(@PathVariable UUID databaseId, Principal principal)
            throws DatabaseNotFoundException, NotAllowedException, SearchServiceException,
            SearchServiceConnectionException, DashboardServiceException, DashboardServiceConnectionException {
        final Database database = databaseService.findForUpdateById(databaseId);
        if (!isReplica(database) || (!AuthUtil.isSystem(principal)
                && !database.getOwnedBy().equals(AuthUtil.getUsername(principal)))) {
            throw new NotAllowedException("Only a local owner or system administrator can restrict a replica");
        }
        databaseService.restrictReplica(database);
        if (database.getDashboardUid() != null) {
            dashboardService.update(database);
        }
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/{databaseId}/visibility")
    @Transactional(rollbackFor = {DashboardServiceException.class, DashboardServiceConnectionException.class})
    @PreAuthorize("hasAuthority('modify-database-visibility')")
    @Observed(name = "dbrepo_database_visibility")
    @Operation(summary = "Update database visibility",
            description = "Updates the database with id on the visibility. Only the database owner can perform this operation. Requires role `modify-database-visibility`.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202",
                    description = "Visibility modified successfully",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = DatabaseBriefDto.class))}),
            @ApiResponse(responseCode = "400",
                    description = "The visibility payload is malformed",
                    content = {@Content}),
            @ApiResponse(responseCode = "403",
                    description = "Visibility modification is not permitted",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Failed to find database in metadata database",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Failed to save in search service",
                    content = {@Content}),
    })
    public ResponseEntity<DatabaseBriefDto> visibility(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                       @Valid @RequestBody DatabaseModifyVisibilityDto data,
                                                       Principal principal) throws DatabaseNotFoundException,
            NotAllowedException, SearchServiceException, SearchServiceConnectionException, DashboardServiceException,
            DashboardServiceConnectionException {
        log.debug("endpoint modify database visibility, databaseId={}, data={}", databaseId, data);
        final Database database = databaseService.findForUpdateById(databaseId);
        validatePrimaryWriteLocation(database);
        if (!database.getOwnedBy().equals(AuthUtil.getUsername(principal))) {
            log.error("Failed to modify database visibility: not owner");
            throw new NotAllowedException("Failed to modify database visibility: not owner");
        }
        if (data.getIsDashboardEnabled() && !data.getIsPublic() && !data.getIsSchemaPublic()) {
            dashboardService.requireUser(database.getOwnedBy());
        }
        final Database database1 = databaseService.modifyVisibility(database, data);
        dashboardService.update(database1);
        return ResponseEntity.accepted()
                .body(filterBrief(metadataMapper.databaseDtoToDatabaseBriefDto(metadataMapper.databaseToDatabaseDto(
                        database1)), principal));
    }

    @PutMapping("/{databaseId}/owner")
    @Transactional(rollbackFor = Exception.class)
    @PreAuthorize("hasAuthority('modify-database-owner')")
    @Observed(name = "dbrepo_database_transfer")
    @Operation(summary = "Update database owner",
            description = "Updates the database with id on the owner. Only the database owner can perform this operation. Requires role `modify-database-owner`.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202",
                    description = "Transfer of ownership was successful",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = DatabaseBriefDto.class))}),
            @ApiResponse(responseCode = "400",
                    description = "Owner payload is malformed",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Database, target user or access could not be found",
                    content = {@Content}),
            @ApiResponse(responseCode = "403",
                    description = "Transfer of ownership is not permitted",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Failed to save in search service",
                    content = {@Content}),
    })
    public ResponseEntity<DatabaseBriefDto> transfer(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                     @Valid @RequestBody DatabaseTransferDto data,
                                                     Principal principal) throws NotAllowedException,
            DataServiceException, DataServiceConnectionException, DatabaseNotFoundException, SearchServiceException,
            SearchServiceConnectionException, DashboardServiceException, DashboardServiceConnectionException, UserNotFoundException, AccessNotFoundException {
        log.debug("endpoint transfer database, databaseId={}, transferDto.username={}", databaseId, data.getUsername());
        final Database database = databaseService.findForUpdateById(databaseId);
        validatePrimaryWriteLocation(database);
        if (!database.getOwnedBy().equals(AuthUtil.getUsername(principal))) {
            log.error("Failed to transfer database: not owner");
            throw new NotAllowedException("Failed to transfer database: not owner");
        }
        userService.findByUsername(data.getUsername());
        if (database.getIsDashboardEnabled() && !database.getIsPublic() && !database.getIsSchemaPublic()) {
            dashboardService.requireUser(data.getUsername());
        }
        final Database updated = databaseService.modifyOwner(database, data.getUsername());
        dashboardService.update(updated);
        return ResponseEntity.accepted()
                .body(filterBrief(metadataMapper.databaseDtoToDatabaseBriefDto(metadataMapper.databaseToDatabaseDto(
                        updated)), principal));
    }

    @PutMapping("/{databaseId}/image")
    @Transactional
    @PreAuthorize("hasAuthority('modify-database-image')")
    @Observed(name = "dbrepo_database_image")
    @Operation(summary = "Update database preview image",
            description = "Updates the database with id on the preview image. Only the database owner can perform this operation. Requires role `modify-database-image`.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202",
                    description = "Modify of image was successful",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = DatabaseBriefDto.class))}),
            @ApiResponse(responseCode = "403",
                    description = "Modify of image is not permitted",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Database could not be found",
                    content = {@Content}),
            @ApiResponse(responseCode = "410",
                    description = "File was not found in the Storage Service",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Failed to save in search service",
                    content = {@Content}),
    })
    public ResponseEntity<DatabaseBriefDto> modifyImage(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                        @Valid @RequestBody DatabaseModifyImageDto data,
                                                        Principal principal) throws NotAllowedException,
            DatabaseNotFoundException, SearchServiceException, SearchServiceConnectionException,
            StorageUnavailableException, StorageNotFoundException {
        log.debug("endpoint modify database image, databaseId={}, data.key={}", databaseId, data.getKey());
        final Database database = databaseService.findForUpdateById(databaseId);
        validatePrimaryWriteLocation(database);
        if (!database.getOwnedBy().equals(AuthUtil.getUsername(principal))) {
            log.error("Failed to update database image: not owner");
            throw new NotAllowedException("Failed to update database image: not owner");
        }
        byte[] image = null;
        if (data.getKey() != null) {
            storageService.requireUploadOwner(data.getKey(), UploadMetadata.ownerId(principal));
            image = storageService.getBytes(data.getKey());
        }
        return ResponseEntity.accepted()
                .body(filterBrief(metadataMapper.databaseDtoToDatabaseBriefDto(metadataMapper.databaseToDatabaseDto(
                        databaseService.modifyImage(database, image))), principal));
    }

    @GetMapping("/{databaseId}/image")
    @Transactional(readOnly = true)
    @Observed(name = "dbrepo_database_image_view")
    @Operation(summary = "Get database preview image",
            description = "Reads a preview when the database or its schema is public, or the caller is its owner, a member or the internal system.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "View of image was successful"),
            @ApiResponse(responseCode = "403",
                    description = "The database preview is not visible to the caller",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Database or user could not be found",
                    content = {@Content})
    })
    public ResponseEntity<byte[]> findPreviewImage(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                   Principal principal)
            throws DatabaseNotFoundException, NotAllowedException {
        log.debug("endpoint get database preview image, databaseId={}", databaseId);
        final Database database = databaseService.findById(databaseId);
        final String username = AuthUtil.getUsername(principal);
        if (!database.getIsPublic() && !database.getIsSchemaPublic() && !AuthUtil.isSystem(principal)
                && !database.getOwnedBy().equals(username)
                && database.getAccesses().stream().noneMatch(access -> access.getUsername().equals(username))) {
            throw new NotAllowedException("Database preview is not visible to the caller");
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .varyBy(HttpHeaders.AUTHORIZATION, HttpHeaders.COOKIE)
                .contentType(MediaType.parseMediaType("image/webp"))
                .body(database.getImage());
    }

    @GetMapping("/{databaseId}")
    @Transactional(readOnly = true)
    @Observed(name = "dbrepo_database_find")
    @Operation(summary = "Find database",
            description = "Finds a database with id.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "Database found successfully",
                    headers = {@Header(name = "X-Username", description = "The authentication username", schema = @Schema(implementation = String.class)),
                            @Header(name = "X-Password", description = "The authentication password", schema = @Schema(implementation = String.class)),
                            @Header(name = "Access-Control-Expose-Headers", description = "Expose custom headers", schema = @Schema(implementation = String.class))},
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = DatabaseBriefDto.class))}),
            @ApiResponse(responseCode = "403",
                    description = "Not allowed to view database",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Database could not be found",
                    content = {@Content})
    })
    public ResponseEntity<DatabaseDto> findById(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                Principal principal,
                                                @RequestParam(name = "include_archived", defaultValue = "false") boolean includeArchived) throws DatabaseNotFoundException,
            NotAllowedException {
        log.debug("endpoint find database, databaseId={}", databaseId);
        final Database database = filterDatabase(databaseService.findById(databaseId), principal);
        final DatabaseDto dto = includeArchived ? metadataMapper.databaseToDatabaseDto(database)
                : metadataMapper.databaseToActiveDatabaseDto(database);
        if (!AuthUtil.isSystem(principal)) {
            final var columns = visibleColumns(database.getTables());
            dto.getTables().forEach(table -> filterTableMetadata(table, columns, principal));
            dto.getViews().forEach(view -> filterViewMetadata(view, principal));
            dto.setIdentifiers(filterIdentifiers(dto.getIdentifiers(), principal));
            dto.setSubsets(filterIdentifiers(dto.getSubsets(), principal));
        }
        final HttpHeaders headers = new HttpHeaders();
        if (AuthUtil.isSystem(principal)) {
            log.trace("attach privileged credential information");
            headers.set("X-Host", database.getContainer().getHost());
            headers.set("X-Port", "" + database.getContainer().getPort());
            headers.set("X-Username", database.getContainer().getPrivilegedUsername());
            headers.set("X-Password", database.getContainer().getPrivilegedPassword());
            headers.set("X-Jdbc-Method", database.getContainer().getImage().getJdbcMethod());
            headers.set("Access-Control-Expose-Headers", "X-Username X-Password X-Jdbc-Method X-Host X-Port");
        }
        return ResponseEntity.status(HttpStatus.OK)
                .headers(headers)
                .body(dto);
    }

    @PutMapping("/{databaseId}/replication-url")
    @Transactional
    @PreAuthorize("hasAnyAuthority('system', 'replication')")
    @Observed(name = "dbrepo_database_replication_url_update")
    @Operation(summary = "Update database replication URL",
            description = "Updates a database replica URL with the remote database id.",
            security = {@SecurityRequirement(name = "basicAuth")},
            hidden = true)
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202",
                    description = "Updated database replication URL successfully",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = DatabaseBriefDto.class))}),
            @ApiResponse(responseCode = "400",
                    description = "Replication URL update payload is malformed",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Database could not be found",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Search service returned an error",
                    content = {@Content})
    })
    public ResponseEntity<DatabaseBriefDto> updateReplicationUrl(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                                 @Valid @RequestBody DatabaseUpdateReplicationUrlDto data)
            throws DatabaseNotFoundException, SearchServiceException, SearchServiceConnectionException,
            MalformedException {
        log.debug("endpoint update database replication URL, databaseId={}, replicaUrl={}", databaseId,
                data.getReplicaUrl());
        final Database database = databaseService.updateReplicationUrl(databaseId, data);
        return ResponseEntity.accepted()
                .body(metadataMapper.databaseToDatabaseBriefDto(database));
    }

    @GetMapping("/replica/{replicaDatabaseId}/local-id")
    @Transactional(readOnly = true)
    @PreAuthorize("hasAnyAuthority('system', 'replication')")
    @Observed(name = "dbrepo_database_replica_to_local_id")
    @Operation(summary = "Find local database id by replica database id",
            security = {@SecurityRequirement(name = "basicAuth")},
            hidden = true)
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "Local database id found",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = LocalDatabaseIdDto.class))}),
            @ApiResponse(responseCode = "404",
                    description = "Database with replica database id could not be found",
                    content = {@Content})
    })
    public ResponseEntity<LocalDatabaseIdDto> findLocalDatabaseIdByReplicaDatabaseId(
            @NotNull @PathVariable("replicaDatabaseId") UUID replicaDatabaseId) throws DatabaseNotFoundException {
        log.debug("endpoint find local database id by replica database id, replicaDatabaseId={}", replicaDatabaseId);
        return ResponseEntity.ok(databaseService.findLocalDatabaseIdByReplicaDatabaseId(replicaDatabaseId));
    }

    @GetMapping("/replication-access")
    @Transactional(readOnly = true)
    @PreAuthorize("hasAuthority('system')")
    @Operation(summary = "List target replica user access",
            security = {@SecurityRequirement(name = "bearerAuth")})
    public ResponseEntity<List<ReplicationAccessDto>> findReplicationAccess() {
        return ResponseEntity.ok(replicationAccessService.findAll());
    }

    @GetMapping("/replication-access/pending")
    @Transactional(readOnly = true)
    @PreAuthorize("hasAuthority('system')")
    @Operation(summary = "List target replicas with pending user access",
            security = {@SecurityRequirement(name = "bearerAuth")})
    public ResponseEntity<List<ReplicationAccessDto>> findPendingReplicationAccess() {
        return ResponseEntity.ok(replicationAccessService.findPending());
    }

    @PostMapping("/{databaseId}/replication-access/reconcile")
    @PreAuthorize("hasAuthority('system')")
    @Operation(summary = "Reconcile replica read-only access",
            description = "Revoke legacy local write privileges without changing owner mappings.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "204", description = "Reconciled replica access"),
            @ApiResponse(responseCode = "403", description = "Replica access reconciliation is not allowed", content = {@Content}),
            @ApiResponse(responseCode = "404", description = "Database not found", content = {@Content}),
            @ApiResponse(responseCode = "502", description = "Connection to data or search service failed", content = {@Content}),
            @ApiResponse(responseCode = "503", description = "Data or search service returned an error", content = {@Content})
    })
    public ResponseEntity<Void> reconcileReplicationAccess(@PathVariable UUID databaseId) throws NotAllowedException,
            DataServiceException, DataServiceConnectionException, DatabaseNotFoundException, SearchServiceException,
            SearchServiceConnectionException {
        replicationAccessService.reconcile(databaseId);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/{databaseId}/replication-access")
    @Transactional(rollbackFor = Exception.class)
    @PreAuthorize("hasAuthority('system')")
    @Operation(summary = "Map a target replica owner to a local user",
            security = {@SecurityRequirement(name = "bearerAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202", description = "Mapped replica owner"),
            @ApiResponse(responseCode = "403", description = "Replica owner mapping is not allowed", content = {@Content}),
            @ApiResponse(responseCode = "404", description = "Database or local user not found", content = {@Content}),
            @ApiResponse(responseCode = "502", description = "Connection to data or search service failed", content = {@Content}),
            @ApiResponse(responseCode = "503", description = "Data or search service returned an error", content = {@Content})
    })
    public ResponseEntity<ReplicationAccessDto> mapReplicationAccess(
            @NotNull @PathVariable("databaseId") UUID databaseId,
            @Valid @RequestBody ReplicationAccessMappingDto data) throws DatabaseNotFoundException,
            UserNotFoundException, NotAllowedException, DataServiceException, DataServiceConnectionException,
            SearchServiceException, SearchServiceConnectionException {
        return ResponseEntity.accepted()
                .body(replicationAccessService.map(databaseService.findById(databaseId), data.getLocalUsername()));
    }

    private boolean hasReplicaUrls(CreateDatabaseDto data) {
        return data.getReplicaUrls() != null && !data.getReplicaUrls().isEmpty();
    }

    private void replaceLocalReplicaUrlWithCreationLocation(CreateDatabaseDto data) {
        if (data.getReplicaUrls() == null || data.getCreationLocation() == null) {
            return;
        }
        data.setReplicaUrls(data.getReplicaUrls()
                .stream()
                .map(replicaUrl -> replicaUrl.equals(baseUrl) ? data.getCreationLocation() : replicaUrl)
                .toList());
    }

    private UserDto replicationUser() {
        return UserDto.builder()
                .id(UUID.nameUUIDFromBytes(("dbrepo-replication:" + replicationUsername)
                        .getBytes(StandardCharsets.UTF_8)))
                .username(replicationUsername)
                .password(replicationPassword)
                .attributes(UserAttributesDto.builder()
                        .mariadbPassword(replicationPassword)
                        .theme("light")
                        .language("en")
                        .build())
                .build();
    }

}
