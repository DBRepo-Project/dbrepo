package at.ac.tuwien.ifs.dbrepo.core.api.database.query;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.extern.jackson.Jacksonized;

import java.util.List;
import java.util.Set;
import java.util.UUID;

@Getter
@Setter
@Builder
@EqualsAndHashCode
@NoArgsConstructor
@AllArgsConstructor
@Jacksonized
@ToString
public class SubsetDto {

    @NotNull
    @Schema(description = "The id(s) of the column(s)")
    @com.fasterxml.jackson.databind.annotation.JsonDeserialize(as = java.util.LinkedHashSet.class)
    private Set<@NotNull @Valid SubsetColumnDto> columns;

    @NotEmpty
    @JsonProperty("datasource_ids")
    @Schema(description = "The table(s) that are selected")
    @com.fasterxml.jackson.databind.annotation.JsonDeserialize(as = java.util.LinkedHashSet.class)
    private Set<@NotNull UUID> datasourceIds;

    @Schema(description = "The join(s) that are applied")
    @com.fasterxml.jackson.databind.annotation.JsonDeserialize(as = java.util.LinkedHashSet.class)
    private Set<@NotNull @Valid JoinDto> joins;

    private List<@NotNull @Valid FilterDto> filters;

    @com.fasterxml.jackson.databind.annotation.JsonDeserialize(as = java.util.LinkedHashSet.class)
    private Set<@NotNull @Valid OrderDto> orders;

}
