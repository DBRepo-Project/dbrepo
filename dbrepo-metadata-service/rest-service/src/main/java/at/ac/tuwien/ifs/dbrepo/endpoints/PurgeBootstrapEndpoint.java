package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.core.api.replication.DatabaseBootstrapDto.Tombstone;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.PurgeBootstrapReceiptDto;
import at.ac.tuwien.ifs.dbrepo.service.PurgeBootstrapService;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@Hidden
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/database")
@PreAuthorize("hasAuthority('replication')")
public class PurgeBootstrapEndpoint {
    private final PurgeBootstrapService service;

    @GetMapping("/purge-bootstrap-capability")
    public int capability() {
        return 1;
    }

    @GetMapping("/{db}/purge-bootstrap")
    public ResponseEntity<PurgeBootstrapService.Manifest> manifest(@PathVariable UUID db, @RequestParam String targetSite,
                                                                   @RequestParam UUID targetDatabaseId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.manifest(db, targetSite, targetDatabaseId));
    }

    @PostMapping("/{db}/purge-bootstrap/{table}")
    public PurgeBootstrapReceiptDto install(@PathVariable UUID db, @PathVariable UUID table,
                                            @Valid @RequestBody Tombstone tombstone) {
        return service.confirm(db, table, tombstone);
    }

    @GetMapping("/{db}/purge-bootstrap/{table}/receipt")
    public ResponseEntity<PurgeBootstrapReceiptDto> receipt(@PathVariable UUID db, @PathVariable UUID table,
                                                             @RequestParam UUID sourceDatabaseId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.receipt(db, sourceDatabaseId, table));
    }
}
