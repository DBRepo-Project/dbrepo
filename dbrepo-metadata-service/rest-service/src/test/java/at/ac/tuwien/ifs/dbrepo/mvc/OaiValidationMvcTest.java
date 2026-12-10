package at.ac.tuwien.ifs.dbrepo.mvc;

import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.IdentifierStatusType;
import at.ac.tuwien.ifs.dbrepo.core.test.BaseTest;
import at.ac.tuwien.ifs.dbrepo.metadata.IdentifierRepository;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class OaiValidationMvcTest extends BaseTest {
    @Autowired private MockMvc mockMvc;
    @MockitoBean
    private IdentifierRepository identifiers;

    @ParameterizedTest
    @CsvSource({
            "verb=unknown, badVerb, verb",
            "verb=GetRecord&identifier=oai:invalid, badArgument, identifier",
            "verb=ListRecords&from=2025-02-30, badArgument, from",
            "verb=ListIdentifiers&until=2024-01-01&from=2025-01-01, badArgument, until",
            "verb=ListIdentifiers&from=2024-01-01&from=2024-01-02, badArgument, from",
            "verb=ListRecords&resumptionToken=invalid, badResumptionToken, resumptionToken",
            "verb=ListRecords&metadataPrefix=unknown, cannotDisseminateFormat, metadataPrefix"})
    void invalidArgumentNamesTheFieldInOaiXml(String query, String error, String field) throws Exception {
        mockMvc.perform(get("/api/v1/oai?" + query)).andExpect(status().isBadRequest())
                .andExpect(xpath("//error[@code='" + error + "']").string(containsString(field)));
    }

    @ParameterizedTest
    @CsvSource({"oai_dc,dc", "oai_datacite,oai_datacite", "datacite,resource"})
    void listRecordsHonorsSupportedFormats(String format, String root) throws Exception {
        var record = IDENTIFIER_1.toBuilder()
                .status(IdentifierStatusType.PUBLISHED).build();
        when(identifiers.findAll()).thenReturn(List.of(record));
        mockMvc.perform(get("/api/v1/oai").param("verb", "ListRecords").param("metadataPrefix", format))
                .andExpect(status().isOk())
                .andExpect(xpath("//ListRecords/record/metadata/*[local-name()='" + root + "']").exists());
    }

}
