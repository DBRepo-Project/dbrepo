package at.ac.tuwien.ifs.dbrepo;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"springdoc.api-docs.enabled=true", "springdoc.api-docs.version=OPENAPI_3_1"})
@AutoConfigureMockMvc(addFilters = false)
class ExportOpenApiTest {
    @Test
    void export(@Autowired MockMvc mvc) throws Exception {
        byte[] schema = mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        Files.write(Path.of(System.getenv("DBREPO_SCHEMA_OUT")), schema);
    }
}
