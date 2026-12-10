package at.ac.tuwien.ifs.dbrepo.core.api.database.table;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import lombok.*;
import lombok.extern.jackson.Jacksonized;

import java.util.Map;

@Getter
@Setter
@Builder
@EqualsAndHashCode
@NoArgsConstructor
@AllArgsConstructor
@Jacksonized
@ToString
public class TupleUpdateDto {

    @NotEmpty
    @Schema(description = "The key-value data map", example = "{\"key\": \"value\"}")
    private Map<String, Object> data;

    @NotEmpty
    @Schema(description = "The map of conditions", example = "{\"id\": 1}")
    private Map<String, Object> keys;

}