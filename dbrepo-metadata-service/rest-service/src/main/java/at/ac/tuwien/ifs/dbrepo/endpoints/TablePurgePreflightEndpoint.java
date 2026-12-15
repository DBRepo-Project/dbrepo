package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.service.TablePurgePreflightService;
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
}
