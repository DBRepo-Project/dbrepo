package at.ac.tuwien.ifs.dbrepo.core.api.database;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "Public metadata for an evolving database. Publication does not grant data access.")
public record PublishDatabaseDto(
        @NotBlank @Size(max = 255) String title,
        @NotBlank @Size(max = 255) String creator,
        @NotBlank @Size(max = 255) String publisher) {
}
