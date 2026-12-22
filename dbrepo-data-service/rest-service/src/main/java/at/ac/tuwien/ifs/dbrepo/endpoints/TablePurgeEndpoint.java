package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.core.exception.DatabaseNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.exception.MetadataServiceException;
import at.ac.tuwien.ifs.dbrepo.core.exception.RemoteUnavailableException;
import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.gateway.MetadataServiceGateway;
import at.ac.tuwien.ifs.dbrepo.service.impl.TablePurgeService;
import io.swagger.v3.oas.annotations.Hidden;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.sql.SQLException;
import java.util.UUID;

@Hidden
@RestController
@RequestMapping("/api/v1/database/{databaseId}/table/{tableId}")
@PreAuthorize("hasAuthority('system')")
public class TablePurgeEndpoint {
    private final MetadataServiceGateway metadata;
    private final TablePurgeService purge;

    public TablePurgeEndpoint(MetadataServiceGateway metadata, TablePurgeService purge) {
        this.metadata = metadata;
        this.purge = purge;
    }

    @GetMapping("/purge-blockers")
    public TablePurgeService.PhysicalInventory blockers(@PathVariable UUID databaseId, @PathVariable UUID tableId)
            throws DatabaseNotFoundException, TableNotFoundException, RemoteUnavailableException, MetadataServiceException, SQLException {
        return purge.blockers(metadata.getDatabaseById(databaseId), metadata.getTableById(databaseId, tableId));
    }

    @GetMapping("/purge-subsets")
    public TablePurgeService.SubsetInventory subsets(@PathVariable UUID databaseId, @PathVariable UUID tableId)
            throws DatabaseNotFoundException, TableNotFoundException, RemoteUnavailableException, MetadataServiceException, SQLException {
        return purge.subsets(metadata.getDatabaseById(databaseId), metadata.getTableById(databaseId, tableId));
    }

    @DeleteMapping("/purge")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void execute(@PathVariable UUID databaseId, @PathVariable UUID tableId, @RequestParam UUID operationId)
            throws DatabaseNotFoundException, TableNotFoundException, RemoteUnavailableException, MetadataServiceException, SQLException {
        purge.purge(metadata.getDatabaseById(databaseId), metadata.getTableById(databaseId, tableId), operationId);
    }
}
