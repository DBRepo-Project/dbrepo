package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob.Status;
import at.ac.tuwien.ifs.dbrepo.service.TablePurgeService;
import at.ac.tuwien.ifs.dbrepo.utils.AuthUtil;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.security.Principal;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/database/{databaseId}/table/{tableId}")
@PreAuthorize("hasAuthority('system')")
public class TablePurgeEndpoint {
    public record Request(@NotBlank @Size(max = 2048) String reason) {}

    private final TablePurgeService service;

    @PostMapping("/purge")
    @Operation(summary = "Request permanent erasure of an archived table")
    public ResponseEntity<TablePurgeJob> request(@PathVariable UUID databaseId, @PathVariable UUID tableId,
                                                @Valid @RequestBody Request request, Principal principal)
            throws TableNotFoundException {
        final var job = service.request(databaseId, tableId, AuthUtil.getUsername(principal), request.reason());
        return ResponseEntity.status(job.getStatus() == Status.COMPLETED ? 200 : 202)
                .location(URI.create("/api/v1/database/" + databaseId + "/table/" + tableId + "/purge"))
                .cacheControl(CacheControl.noStore()).body(job);
    }

    @GetMapping("/purge")
    @Operation(summary = "Read the audit record and progress of an archived table purge")
    public ResponseEntity<TablePurgeJob> status(@PathVariable UUID databaseId, @PathVariable UUID tableId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.status(databaseId, tableId));
    }

    @GetMapping("/purge-authorization")
    @Operation(hidden = true)
    public ResponseEntity<TablePurgeService.Authorization> authorize(@PathVariable UUID databaseId, @PathVariable UUID tableId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.authorization(databaseId, tableId));
    }
}
