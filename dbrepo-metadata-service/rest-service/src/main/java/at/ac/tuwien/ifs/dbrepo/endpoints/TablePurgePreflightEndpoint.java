package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.service.TablePurgePreflightService;
import at.ac.tuwien.ifs.dbrepo.service.TablePurgeService;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/database/{databaseId}/table/{tableId}/purge")
public class TablePurgePreflightEndpoint {
    private final TablePurgePreflightService preflight;
    private final TablePurgeService jobs;

    @GetMapping("/preflight")
    @PreAuthorize("hasAuthority('system')")
    @Operation(summary = "Inspect archived table purge dependencies",
            description = "Returns a read-only snapshot of local metadata, query-store and replication evidence. "
                    + "Candidate IDs require dependency resolution. Direct table identifier IDs include drafts. "
                    + "Unavailable external inventories add blockers. The snapshot grants no execution approval.",
            security = {@SecurityRequirement(name = "basicAuth"), @SecurityRequirement(name = "bearerAuth")})
    public TablePurgePreflightService.Report inspect(@PathVariable UUID databaseId, @PathVariable UUID tableId)
            throws TableNotFoundException {
        return preflight.inspect(databaseId, tableId);
    }

    @GetMapping(value = "/preflight", params = "coordinated=true")
    @PreAuthorize("hasAuthority('system')")
    @Operation(summary = "Inspect this site's dependencies for a coordinated table purge",
            description = "Uses the roster retained by the existing purge request. Returns blockers for unverifiable mappings, "
                    + "broker queues and unresolved local evidence. Other participants acknowledge their own inventory.")
    public TablePurgePreflightService.Report inspectCoordinated(@PathVariable UUID databaseId, @PathVariable UUID tableId)
            throws TableNotFoundException {
        final var job = jobs.status(databaseId, tableId);
        if (job.getCoordinatorSite() == null || job.getSites().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The purge request has no coordinated roster");
        }
        return preflight.inspectCoordinated(databaseId, tableId, job.getSites());
    }
}
