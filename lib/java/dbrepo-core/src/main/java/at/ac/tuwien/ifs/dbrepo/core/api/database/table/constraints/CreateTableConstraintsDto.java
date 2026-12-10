package at.ac.tuwien.ifs.dbrepo.core.api.database.table.constraints;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotBlank;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.constraints.foreign.CreateForeignKeyDto;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.extern.jackson.Jacksonized;

import java.util.List;
import java.util.Set;

@Getter
@Setter
@Builder
@EqualsAndHashCode
@NoArgsConstructor
@AllArgsConstructor
@Jacksonized
@ToString
public class CreateTableConstraintsDto {

    @NotNull
    @Schema(description = "The list of unique column(s)", example = "[]")
    private List<@NotEmpty List<@NotBlank String>> uniques;

    @NotNull
    @JsonProperty("foreign_keys")
    private List<@NotNull @Valid CreateForeignKeyDto> foreignKeys;

    @NotNull
    @Schema(description = "The list of unique column(s)", example = "[]")
    private Set<@NotBlank String> checks;

    @NotEmpty
    @JsonProperty("primary_key")
    @Schema(description = "The list of primary key column(s)", example = "[\"id\"]")
    private List<@NotBlank String> primaryKey;

}
