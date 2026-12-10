package at.ac.tuwien.ifs.dbrepo.core.api.database.table.constraints.foreign;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotBlank;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.*;
import lombok.extern.jackson.Jacksonized;

import java.util.List;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Jacksonized
@ToString
public class CreateForeignKeyDto {

    @NotEmpty
    @Schema(description = "The list of local columns that reference a foreign set of columns", example = "[\"id\"]")
    private List<@NotBlank String> columns;

    @NotBlank
    @Schema(description = "The name of the foreign table", example = "sensor")
    @JsonProperty("referenced_table")
    private String referencedTable;

    @NotEmpty
    @Schema(description = "The list of foreign columns", example = "[\"other_id\"]")
    @JsonProperty("referenced_columns")
    private List<@NotBlank String> referencedColumns;

    @JsonProperty("on_update")
    @Schema(description = "The integrity action when updating tuples", example = "cascade")
    private ReferenceTypeDto onUpdate;

    @JsonProperty("on_delete")
    @Schema(description = "The integrity action when deleting tuples", example = "cascade")
    private ReferenceTypeDto onDelete;
}
