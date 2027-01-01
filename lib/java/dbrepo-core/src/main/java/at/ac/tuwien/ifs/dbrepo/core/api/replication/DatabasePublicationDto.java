package at.ac.tuwien.ifs.dbrepo.core.api.replication;

import at.ac.tuwien.ifs.dbrepo.core.api.database.PublishDatabaseDto;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.UUID;

/** Issued by the origin. A receiving site must never allocate a replacement record. */
public record DatabasePublicationDto(@NotNull UUID id, @NotNull Instant publishedAt,
                                     @NotNull String recordUrl, @NotNull @Valid PublishDatabaseDto metadata) {
}
