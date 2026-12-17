package at.ac.tuwien.ifs.dbrepo.endpoints;

import at.ac.tuwien.ifs.dbrepo.service.DistributedPurgePeers;
import io.swagger.v3.oas.annotations.Hidden;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@Hidden
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/database/{databaseId}/table/{tableId}/purge/peer/{operationId}")
@PreAuthorize("hasAuthority('replication')")
public class DistributedPurgePeerEndpoint {
    private final DistributedPurgePeers peers;

    @GetMapping
    public ResponseEntity<DistributedPurgePeers.Manifest> manifest(@PathVariable UUID databaseId,
            @PathVariable UUID tableId, @PathVariable UUID operationId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(peers.manifest(databaseId, tableId, operationId));
    }

    @PostMapping
    public ResponseEntity<DistributedPurgePeers.Acknowledgement> enroll(@PathVariable UUID databaseId,
            @PathVariable UUID tableId, @PathVariable UUID operationId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(peers.enroll(databaseId, tableId, operationId));
    }
}
