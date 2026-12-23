package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.core.api.database.table.CreateTableDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.LocalTableIdDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TableBriefDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TableDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TableUpdateDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TableUpdateReplicationUrlDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.columns.ColumnDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.columns.ColumnTypeDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.columns.CreateTableColumnDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.columns.concepts.ColumnSemanticsUpdateDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.TableNotificationDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.DatabaseAccess;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.Table;
import at.ac.tuwien.ifs.dbrepo.core.exception.*;
import at.ac.tuwien.ifs.dbrepo.core.mapper.MetadataMapper;
import at.ac.tuwien.ifs.dbrepo.service.DashboardService;
import at.ac.tuwien.ifs.dbrepo.service.DatabaseService;
import at.ac.tuwien.ifs.dbrepo.service.ReplicationService;
import at.ac.tuwien.ifs.dbrepo.service.TableService;
import at.ac.tuwien.ifs.dbrepo.utils.AuthUtil;
import at.ac.tuwien.ifs.dbrepo.validation.EndpointValidator;
import io.micrometer.observation.annotation.Observed;
import io.swagger.v3.oas.annotations.Operation;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.stream.Collectors;

@Slf4j
@CrossOrigin(origins = "*")
@RestController
@RequestMapping(path = "/api/v1/database/{databaseId}/table")
public class TableEndpoint extends RestEndpoint {

    private final TableService tableService;
    private final MetadataMapper metadataMapper;
    private final DatabaseService databaseService;
    private final DashboardService dashboardService;
    private final EndpointValidator endpointValidator;
    private final ReplicationService replicationService;

    @Autowired
    public TableEndpoint(TableService tableService, MetadataMapper metadataMapper, DatabaseService databaseService,
                         DashboardService dashboardService, EndpointValidator endpointValidator,
                         ReplicationService replicationService) {
        this.tableService = tableService;
        this.metadataMapper = metadataMapper;
        this.databaseService = databaseService;
        this.dashboardService = dashboardService;
        this.endpointValidator = endpointValidator;
        this.replicationService = replicationService;
    }

    @GetMapping
    @Transactional(readOnly = true)
    @Observed(name = "dbrepo_tables_findall")
    @Operation(summary = "List tables",
            description = "Lists all tables known to the metadata database. When a database has a hidden schema (i.e. when `is_schema_public` is `false`), then the user needs to have at least read access and the role `list-tables`.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "List tables",
                    content = {@Content(
                            mediaType = "application/json",
                            array = @ArraySchema(schema = @Schema(implementation = TableBriefDto.class)))}),
            @ApiResponse(responseCode = "403",
                    description = "List tables not permitted",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Database could not be found",
                    content = {@Content}),
    })
    public ResponseEntity<List<TableBriefDto>> list(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                    Principal principal) throws NotAllowedException,
            DatabaseNotFoundException, UserNotFoundException, AccessNotFoundException {
        log.debug("endpoint list tables, databaseId={}", databaseId);
        final Database database = databaseService.findById(databaseId);
        endpointValidator.validateOnlyPrivateSchemaAccess(database, principal);
        endpointValidator.validateOnlyPrivateSchemaHasRole(database, principal, "list-tables");
        return ResponseEntity.ok(filterTables(database, principal)
                .stream()
                .filter(table -> table.getArchivedAt() == null)
                .map(metadataMapper::tableToTableBriefDto)
                .collect(Collectors.toList()));
    }

    public List<Table> filterTables(Database database, Principal principal) {
        final List<Table> tables = database.getTables();
        DatabaseAccess access = null;
        if (principal != null) {
            if (AuthUtil.isSystem(principal)) {
                return tables;
            }
            final Optional<DatabaseAccess> optional = database.getAccesses()
                    .stream()
                    .filter(a -> a.getUsername().equals(AuthUtil.getUsername(principal)))
                    .findFirst();
            if (optional.isPresent()) {
                access = optional.get();
            }
        }
        final Boolean hasAccess = access != null;
        return tables.stream()
                .filter(t -> t.getIsPublic() || t.getIsSchemaPublic() || hasAccess)
                .toList();
    }

    @PutMapping("/{tableId}/statistic")
    @Transactional
    @PreAuthorize("hasAuthority('update-table-statistic') or hasAnyAuthority('system')")
    @Observed(name = "dbrepo_statistic_table_update")
    @Operation(summary = "Update statistics",
            description = "Updates basic statistical properties (min, max, mean, median, std.dev) for numerical columns in a table with id. This action can only be performed by the table owner. Requires role `update-table-statistic`.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202",
                    description = "Updated table statistics successfully"),
            @ApiResponse(responseCode = "400",
                    description = "Failed to map column statistic to known columns",
                    content = {@Content}),
            @ApiResponse(responseCode = "403",
                    description = "Not the owner",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Failed to find database/table in metadata database",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Failed to save in search service",
                    content = {@Content}),
    })
    public ResponseEntity<Void> updateStatistic(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                @NotNull @PathVariable("tableId") UUID tableId,
                                                Principal principal)
            throws TableNotFoundException, DatabaseNotFoundException, SearchServiceException, NotAllowedException,
            SearchServiceConnectionException, MalformedException, DataServiceException, DataServiceConnectionException {
        log.debug("endpoint update table statistics, databaseId={}, tableId={}", databaseId, tableId);
        final Database database = databaseService.findById(databaseId);
        final Table table = tableService.findById(database, tableId);
        if (!table.getOwnedBy().equals(AuthUtil.getUsername(principal)) && !AuthUtil.isSystem(principal)) {
            log.error("Failed to update table statistics: not owner");
            throw new NotAllowedException("Failed to update table statistics: not owner");
        }
        tableService.updateStatistics(table);
        return ResponseEntity.accepted()
                .build();
    }

    @PutMapping("/{tableId}/column/{columnId}")
    @Transactional
    @PreAuthorize("hasAuthority('modify-table-column-semantics') or hasAuthority('modify-foreign-table-column-semantics')")
    @Observed(name = "dbrepo_semantics_column_save")
    @Operation(summary = "Update semantics",
            description = "Updates column semantics of a table column with id. Only the table owner with at least *READ* access to the associated database can update the column semantics (requires role `modify-table-column-semantics`) or foreign table columns if role `modify-foreign-table-column-semantics`.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202",
                    description = "Updated column semantics successfully",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = ColumnDto.class))}),
            @ApiResponse(responseCode = "400",
                    description = "Update semantic concept query is malformed or update unit of measurement query is malformed",
                    content = {@Content}),
            @ApiResponse(responseCode = "403",
                    description = "Access to the database is forbidden",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Failed to find user/table/database/ontology in metadata database",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Failed to save in search service",
                    content = {@Content}),
    })
    public ResponseEntity<ColumnDto> updateColumn(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                  @NotNull @PathVariable("tableId") UUID tableId,
                                                  @NotNull @PathVariable("columnId") UUID columnId,
                                                  @NotNull @Valid @RequestBody ColumnSemanticsUpdateDto updateDto,
                                                  Principal principal) throws NotAllowedException,
            MalformedException, DataServiceException, DataServiceConnectionException, TableNotFoundException,
            DatabaseNotFoundException, AccessNotFoundException, SearchServiceException, OntologyNotFoundException,
            SearchServiceConnectionException, SemanticEntityNotFoundException {
        log.debug("endpoint update table, databaseId={}, tableId={}, columnId={}", databaseId,
                tableId, columnId);
        final Database database = databaseService.findById(databaseId);
        final Table table = tableService.findById(database, tableId);
        if (!AuthUtil.hasRole(principal, "modify-foreign-table-column-semantics")) {
            endpointValidator.validateOnlyAccess(database, principal, true);
            endpointValidator.validateOnlyOwnerOrWriteAll(table, AuthUtil.getUsername(principal));
        }
        validatePrimaryWriteLocation(database, table);
        tableService.update(tableService.findColumnById(table, columnId), updateDto);
        return ResponseEntity.accepted()
                .build();
    }

    @PostMapping
    @Transactional(rollbackFor = {Exception.class})
    @PreAuthorize("hasAuthority('create-table')")
    @Observed(name = "dbrepo_table_create")
    @Operation(summary = "Create table",
            description = "Creates a table in the database with id. Requires role `create-table`.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "201",
                    description = "Created a new table",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = TableBriefDto.class))}),
            @ApiResponse(responseCode = "400",
                    description = "Create table query is malformed",
                    content = {@Content}),
            @ApiResponse(responseCode = "403",
                    description = "Create table not permitted",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Database, container or user could not be found",
                    content = {@Content}),
            @ApiResponse(responseCode = "409",
                    description = "Create table conflicts with existing table name",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Failed to save in search service",
                    content = {@Content}),
    })
    public ResponseEntity<TableBriefDto> create(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                @NotNull @Valid @RequestBody CreateTableDto data,
                                                Principal principal) throws NotAllowedException, MalformedException,
            DataServiceException, DataServiceConnectionException, DatabaseNotFoundException, UserNotFoundException,
            AccessNotFoundException, TableNotFoundException, TableExistsException, SearchServiceException,
            SearchServiceConnectionException, OntologyNotFoundException, SemanticEntityNotFoundException,
            DashboardServiceException, DashboardServiceConnectionException {
        log.debug("endpoint create table, databaseId={}, data.name={}", databaseId, data.getName());
        if (data.getCreationLocation() != null) {
            throw new NotAllowedException("Only replication requests may specify a creation location");
        }
        final Database database = databaseService.findById(databaseId);
        databaseService.lockForUpdate(database);
        validatePrimaryWriteLocation(database);
        endpointValidator.validateOnlyAccess(database, principal, true);
        ensureReplicationKeyColumn(database, data);
        endpointValidator.validateColumnCreateConstraints(data);
        final Table table = tableService.createTable(database, data, principal);
        if (replicationService != null && data.getCreationLocation() == null && hasReplicaLocations(database)) {
            replicationService.replicateTable(data, databaseId, new ArrayList<>(database.getReplicaUrls()),
                    table.getId());
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(metadataMapper.tableToTableBriefDto(table));
    }

    @PostMapping("/replicate")
    @Transactional(rollbackFor = {Exception.class})
    @PreAuthorize("hasAnyAuthority('system', 'replication')")
    @Observed(name = "dbrepo_table_replicate")
    @Operation(summary = "Replicate table creation",
            description = "Creates a table from a replication notification.",
            security = {@SecurityRequirement(name = "basicAuth")},
            hidden = true)
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "Replicated table already exists",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = TableBriefDto.class))}),
            @ApiResponse(responseCode = "201",
                    description = "Replicated table successfully",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = TableBriefDto.class))}),
            @ApiResponse(responseCode = "400",
                    description = "Replication table payload is malformed",
                    content = {@Content}),
            @ApiResponse(responseCode = "403",
                    description = "Replication table creation is forbidden",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Database, table, access, user, ontology, or semantic entity could not be found",
                    content = {@Content}),
            @ApiResponse(responseCode = "409",
                    description = "Table already exists",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to downstream service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Downstream service returned an error",
                    content = {@Content})
    })
    public ResponseEntity<TableBriefDto> replicate(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                   @NotNull @Valid @RequestBody TableNotificationDto notification,
                                                   Principal principal)
            throws NotAllowedException, MalformedException, DataServiceException, DataServiceConnectionException,
            DatabaseNotFoundException, UserNotFoundException, AccessNotFoundException, TableNotFoundException,
            TableExistsException, SearchServiceException, SearchServiceConnectionException,
            OntologyNotFoundException, SemanticEntityNotFoundException, DashboardServiceException,
            DashboardServiceConnectionException {
        if (notification == null || notification.getCreateTableDto() == null) {
            throw new MalformedException("Replication table payload is missing");
        }
        if (notification.getCreationId() == null) {
            throw new MalformedException("Replication table creation id is missing");
        }
        final Database database = databaseService.findForUpdateById(databaseId);
        final Table existing = findExistingReplicatedTable(database, notification.getCreationId());
        if (existing != null) {
            tableService.requireReplicatedTableAvailable(databaseId, notification.getCreationId(), existing.getInternalName());
            return ResponseEntity.status(HttpStatus.OK)
                    .body(metadataMapper.tableToTableBriefDto(existing));
        }
        final Table table = tableService.createTable(database, notification.getCreateTableDto(), principal,
                notification.getCreationId());
        dashboardService.update(table.getDatabase());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(metadataMapper.tableToTableBriefDto(table));
    }

    private Table findExistingReplicatedTable(Database database, UUID creationId) {
        try {
            final LocalTableIdDto localId = tableService.findLocalTableIdByReplicaTableId(creationId);
            return tableService.findById(database, localId.getLocalTableId());
        } catch (DatabaseNotFoundException | TableNotFoundException e) {
            return null;
        }
    }

    @PutMapping("/{tableId}")
    @Transactional(rollbackFor = {Exception.class})
    @PreAuthorize("hasAuthority('update-table') or hasAuthority('system')")
    @Observed(name = "dbrepo_table_update")
    @Operation(summary = "Update table",
            description = "Updates a table in the database with id. Requires role `update-table` or `system`.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202",
                    description = "Updated the table",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = TableBriefDto.class))}),
            @ApiResponse(responseCode = "400",
                    description = "Update table visibility payload is malformed",
                    content = {@Content}),
            @ApiResponse(responseCode = "403",
                    description = "Update table visibility not permitted",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Table could not be found",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Failed to save in search service",
                    content = {@Content}),
    })
    public ResponseEntity<TableBriefDto> update(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                @NotNull @PathVariable("tableId") UUID tableId,
                                                @NotNull @Valid @RequestBody TableUpdateDto data,
                                                Principal principal) throws NotAllowedException,
            DataServiceException, DataServiceConnectionException, DatabaseNotFoundException, TableNotFoundException,
            SearchServiceException, SearchServiceConnectionException, DashboardServiceException,
            DashboardServiceConnectionException {
        log.debug("endpoint update table, databaseId={}, data.is_public={}, data.is_schema_public={}",
                databaseId, data.getIsPublic(), data.getIsSchemaPublic());
        final Database database = databaseService.findById(databaseId);
        final Table table = tableService.findById(database, tableId);
        if (!table.getOwnedBy().equals(AuthUtil.getUsername(principal)) && !AuthUtil.isSystem(principal)) {
            log.error("Failed to update table: not owner");
            throw new NotAllowedException("Failed to update table: not owner");
        }
        validatePrimaryWriteLocation(database, table);
        return ResponseEntity.accepted()
                .body(metadataMapper.tableToTableBriefDto(tableService.updateTable(table, data)));
    }

    @GetMapping("/{tableId}")
    @Transactional(readOnly = true)
    @Observed(name = "dbrepo_tables_find")
    @Operation(summary = "Find table",
            description = "Finds a table with id. When a table is hidden (i.e. when `is_public` is `false`), then the user needs to have at least read access and the role `find-table`. When the `system` role is present, the endpoint responds with additional connection metadata in the header.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "Find table successfully",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = TableDto.class))}),
            @ApiResponse(responseCode = "403",
                    description = "Access to the database is forbidden",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Table, database or container could not be found",
                    content = {@Content}),
    })
    public ResponseEntity<TableDto> findById(@NotNull @PathVariable("databaseId") UUID databaseId,
                                             @NotNull @PathVariable("tableId") UUID tableId,
                                             Principal principal) throws TableNotFoundException,
            DatabaseNotFoundException, UserNotFoundException, NotAllowedException {
        log.debug("endpoint find table, databaseId={}, tableId={}", databaseId, tableId);
        final Database database = databaseService.findById(databaseId);
        final Table table = tableService.findById(database, tableId);
        if (principal != null) {
            if (AuthUtil.isSystem(principal)) {
                return ResponseEntity.ok(metadataMapper.tableToTableDto(table));
            }
            final Optional<DatabaseAccess> optional = database.getAccesses()
                    .stream()
                    .filter(a -> a.getUsername().equals(AuthUtil.getUsername(principal)))
                    .findFirst();
            if (table.getIsPublic() || table.getIsSchemaPublic() || optional.isPresent()) {
                return ResponseEntity.ok(filterTableMetadata(metadataMapper.tableToTableDto(table), visibleColumns(filterTables(database, principal)), principal));
            }
        }
        if (!table.getIsPublic() && !table.getIsSchemaPublic()) {
            log.error("Failed to find table: not public and no access found");
            throw new NotAllowedException("Failed to find table: not public and no access found");
        }
        return ResponseEntity.ok(filterTableMetadata(metadataMapper.tableToTableDto(table), visibleColumns(filterTables(database, principal)), principal));
    }

    @DeleteMapping("/{tableId}")
    @Transactional(rollbackFor = Exception.class)
    @PreAuthorize("hasAnyAuthority('system', 'delete-table', 'delete-foreign-table')")
    @Observed(name = "dbrepo_table_delete")
    @Operation(summary = "Delete table",
            description = "Archives a table and removes it from active listings while preserving historical data for stored queries. Requires ownership and role `delete-table`, or role `delete-foreign-table`. A system user can also archive a cited table.",
            security = {@SecurityRequirement(name = "bearerAuth"), @SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202",
                    description = "Delete table successfully"),
            @ApiResponse(responseCode = "400",
                    description = "Delete table query resulted in an invalid query statement",
                    content = {@Content}),
            @ApiResponse(responseCode = "403",
                    description = "Access to the database is forbidden",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Table, database or container could not be found",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Failed to save in search service",
                    content = {@Content}),
    })
    public ResponseEntity<Void> delete(@NotNull @PathVariable("databaseId") UUID databaseId,
                                       @NotNull @PathVariable("tableId") UUID tableId,
                                       Principal principal) throws NotAllowedException,
            DataServiceException, DataServiceConnectionException, TableNotFoundException, DatabaseNotFoundException,
            SearchServiceException, SearchServiceConnectionException, DashboardServiceException,
            DashboardServiceConnectionException {
        log.debug("endpoint delete table, databaseId={}, tableId={}", databaseId, tableId);
        final Database database = databaseService.findForUpdateById(databaseId);
        final Table table = tableService.findById(database, tableId);
        /* roles */
        final boolean system = AuthUtil.isSystem(principal);
        if (!system && !table.getOwnedBy().equals(AuthUtil.getUsername(principal)) && !AuthUtil.hasRole(principal, "delete-foreign-table")) {
            log.error("Failed to delete table: not owned by current user");
            throw new NotAllowedException("Failed to delete table: not owned by current user");
        }
        /* check */
        if (!system && !table.getIdentifiers().isEmpty()) {
            log.error("Failed to delete table: identifier already associated");
            throw new NotAllowedException("Failed to delete table: identifier already associated");
        }
        if (table.getArchivedAt() != null) {
            return ResponseEntity.accepted().build();
        }
        validatePrimaryWriteLocation(database, table);
        table.setArchivedAt(Instant.now().truncatedTo(ChronoUnit.MICROS));
        if (replicationService != null && hasReplicaLocations(database)) {
            replicationService.replicateTableDelete(database, table);
        }
        /* delete table */
        tableService.deleteTable(table);
        dashboardService.updateContent(databaseService.findById(databaseId));
        return ResponseEntity.accepted()
                .build();
    }

    @DeleteMapping("/{tableId}/replicate")
    @Transactional(rollbackFor = Exception.class)
    @PreAuthorize("hasAnyAuthority('system', 'replication')")
    @Observed(name = "dbrepo_table_delete_replica")
    @Operation(summary = "Delete replicated table", hidden = true,
            security = {@SecurityRequirement(name = "basicAuth")})
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202", description = "Deleted replicated table"),
            @ApiResponse(responseCode = "204", description = "Replica table was already deleted"),
            @ApiResponse(responseCode = "404", description = "Database not found", content = {@Content}),
            @ApiResponse(responseCode = "502", description = "Connection to a dependent service failed", content = {@Content}),
            @ApiResponse(responseCode = "503", description = "A dependent service returned an error", content = {@Content})
    })
    public ResponseEntity<Void> deleteReplica(@NotNull @PathVariable("databaseId") UUID databaseId,
                                              @NotNull @PathVariable("tableId") UUID tableId,
                                              @RequestParam(required = false) Instant archivedAt)
            throws DataServiceException, DataServiceConnectionException, DatabaseNotFoundException,
            SearchServiceException, SearchServiceConnectionException, DashboardServiceException,
            DashboardServiceConnectionException {
        final Database database = databaseService.findById(databaseId);
        final Table table;
        try {
            table = tableService.findById(database, tableId);
        } catch (TableNotFoundException e) {
            return ResponseEntity.noContent().build();
        }
        if (table.getArchivedAt() == null && archivedAt != null) {
            table.setArchivedAt(archivedAt);
        }
        tableService.deleteTable(table);
        dashboardService.update(databaseService.findById(databaseId));
        return ResponseEntity.accepted().build();
    }

    @PutMapping("/{tableId}/replication-url")
    @Transactional
    @PreAuthorize("hasAnyAuthority('system', 'replication')")
    @Observed(name = "dbrepo_table_replication_url_update")
    @Operation(summary = "Update table replication URL",
            description = "Updates a table replica URL with the remote table id.",
            security = {@SecurityRequirement(name = "basicAuth")},
            hidden = true)
    @ApiResponses(value = {
            @ApiResponse(responseCode = "202",
                    description = "Updated table replication URL successfully",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = TableBriefDto.class))}),
            @ApiResponse(responseCode = "400",
                    description = "Replication URL update payload is malformed",
                    content = {@Content}),
            @ApiResponse(responseCode = "404",
                    description = "Database or table could not be found",
                    content = {@Content}),
            @ApiResponse(responseCode = "502",
                    description = "Connection to search service failed",
                    content = {@Content}),
            @ApiResponse(responseCode = "503",
                    description = "Search service returned an error",
                    content = {@Content})
    })
    public ResponseEntity<TableBriefDto> updateReplicationUrl(@NotNull @PathVariable("databaseId") UUID databaseId,
                                                              @NotNull @PathVariable("tableId") UUID tableId,
                                                              @NotNull @Valid @RequestBody TableUpdateReplicationUrlDto data)
            throws DatabaseNotFoundException, TableNotFoundException, SearchServiceException,
            SearchServiceConnectionException, MalformedException {
        log.debug("endpoint update table replication URL, databaseId={}, tableId={}, replicaUrl={}", databaseId,
                tableId, data.getReplicaUrl());
        final Table table = tableService.updateReplicationUrl(databaseId, tableId, data);
        return ResponseEntity.accepted()
                .body(metadataMapper.tableToTableBriefDto(table));
    }

    @GetMapping("/replica/{replicaTableId}/local-id")
    @Transactional(readOnly = true)
    @PreAuthorize("hasAnyAuthority('system', 'replication')")
    @Observed(name = "dbrepo_table_replica_to_local_id")
    @Operation(summary = "Find local table id by replica table id",
            security = {@SecurityRequirement(name = "basicAuth")},
            hidden = true)
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200",
                    description = "Local table id found",
                    content = {@Content(
                            mediaType = "application/json",
                            schema = @Schema(implementation = LocalTableIdDto.class))}),
            @ApiResponse(responseCode = "404",
                    description = "Table with replica table id could not be found",
                    content = {@Content})
    })
    public ResponseEntity<LocalTableIdDto> findLocalTableIdByReplicaTableId(
            @NotNull @PathVariable("replicaTableId") UUID replicaTableId) throws TableNotFoundException {
        log.debug("endpoint find local table id by replica table id, replicaTableId={}", replicaTableId);
        return ResponseEntity.ok(tableService.findLocalTableIdByReplicaTableId(replicaTableId));
    }

    private void ensureReplicationKeyColumn(Database database, CreateTableDto data) {
        if (data.getCreationLocation() != null || !hasReplicaLocations(database) || data.getColumns() == null) {
            return;
        }
        final boolean hasReplicationKey = data.getColumns()
                .stream()
                .anyMatch(column -> "replication_key".equals(metadataMapper.nameToInternalName(column.getName())));
        if (!hasReplicationKey) {
            final List<CreateTableColumnDto> columns = new ArrayList<>(data.getColumns());
            columns.add(CreateTableColumnDto.builder()
                    .name("replication_key")
                    .type(ColumnTypeDto.VARCHAR)
                    .size(36L)
                    .nullAllowed(false)
                    .description("Replication key")
                    .build());
            data.setColumns(columns);
        }
        ensureReplicationKeyUnique(data);
    }

    private void ensureReplicationKeyUnique(CreateTableDto data) {
        if (data.getConstraints() == null) {
            return;
        }
        final List<List<String>> uniques = data.getConstraints().getUniques() == null
                ? new ArrayList<>()
                : new ArrayList<>(data.getConstraints().getUniques());
        final boolean hasReplicationKeyUnique = uniques.stream()
                .anyMatch(unique -> unique != null && unique.size() == 1 && unique.get(0) != null
                        && "replication_key".equals(metadataMapper.nameToInternalName(unique.get(0))));
        if (hasReplicationKeyUnique) {
            return;
        }
        uniques.add(List.of("replication_key"));
        data.getConstraints().setUniques(uniques);
    }

    private boolean hasReplicaLocations(Database database) {
        return database.getReplicaUrls() != null && !database.getReplicaUrls().isEmpty();
    }

}
