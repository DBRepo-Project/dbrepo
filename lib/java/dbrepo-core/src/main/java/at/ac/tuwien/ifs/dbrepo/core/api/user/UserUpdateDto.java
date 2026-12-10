package at.ac.tuwien.ifs.dbrepo.core.api.user;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.*;
import lombok.extern.jackson.Jacksonized;

@Getter
@Setter
@Builder
@EqualsAndHashCode
@NoArgsConstructor
@AllArgsConstructor
@Jacksonized
@ToString
public class UserUpdateDto {

    @Schema(example = "Josiah")
    private String firstname;

    @Schema(example = "Carberry")
    private String lastname;

    @Schema(example = "Brown University")
    private String affiliation;

    @Pattern(regexp = "(?:|(?:https?://orcid[.]org/)?[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X])",
            message = "must be an ORCID iD such as 0000-0002-1825-0097 or its orcid.org URL")
    @Schema(example = "0000-0002-1825-0097")
    private String orcid;

    @NotNull
    @Pattern(regexp = "light|dark|light-contrast|dark-contrast", message = "must be light, dark, light-contrast or dark-contrast")
    @Schema(example = "dark", allowableValues = {"light", "dark", "light-contrast", "dark-contrast"})
    private String theme;

    @NotNull
    @Pattern(regexp = "en|de", message = "must be en or de")
    @Schema(example = "en", allowableValues = {"en", "de"})
    private String language;

}
