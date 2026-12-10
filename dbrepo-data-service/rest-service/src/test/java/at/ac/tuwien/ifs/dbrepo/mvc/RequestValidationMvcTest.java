package at.ac.tuwien.ifs.dbrepo.mvc;

import at.ac.tuwien.ifs.dbrepo.config.JacksonConfig;
import at.ac.tuwien.ifs.dbrepo.endpoints.*;
import at.ac.tuwien.ifs.dbrepo.handlers.ApiExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class RequestValidationMvcTest {
    private static MockMvc mvc;
    private static final ObjectMapper json = new JacksonConfig().objectMapper();
    private static final String ID = "00000000-0000-4000-8000-000000000001";

    @BeforeAll
    static void setUp() {
        // Binding errors must be returned before a controller calls its collaborators.
        mvc = MockMvcBuilders.standaloneSetup(
                new AccessEndpoint(null, null, null),
                new AnalyseEndpoint(null, null, null),
                new DatabaseEndpoint(null, null, null, null, null, null),
                new GrantEndpoint(null, null, null),
                new SubsetEndpoint(null, null, null, null, null, null, null, null, null),
                new TableEndpoint(null, null, null, null, null, null, null, null, null),
                new UploadEndpoint(null),
                new ViewEndpoint(null, null, null, null, null, null, null, null, null))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @ParameterizedTest(name = "{0} {1} should identify {3}")
    @CsvSource(delimiter = '|', value = {
            "POST | /api/v1/database/{id}/access/student | {} | type",
            "POST | /api/v1/database/invalid-id/access/student | {} | databaseId",
            "PUT | /api/v1/database/{id}/access/student | {} | type",
            "PUT | /api/v1/database/invalid-id/access/student | {} | databaseId",
            "DELETE | /api/v1/database/invalid-id/access/student | {} | databaseId",
            "GET | /api/v1/image/invalid-id/analyse/schema/upload | {} | imageId",
            "GET | /api/v1/image/{id}/analyse/schema/*.csv | {} | key",
            "GET | /api/v1/database/{id}/analyse/schema/*.csv | {} | key",
            "POST | /api/v1/database | {} | container_id",
            "PUT | /api/v1/database/{id} | {} | password",
            "PUT | /api/v1/database/invalid-id | {} | databaseId",
            "GET | /api/v1/database/invalid-id/analyse/schema/upload | {} | databaseId",
            "GET | /api/v1/database/invalid-id/grant/student | {} | databaseId",
            "HEAD | /api/v1/database/invalid-id/grant/student | {} | databaseId",
            "GET | /api/v1/database/invalid-id/subset | {} | databaseId",
            "GET | /api/v1/database/invalid-id/subset/{id} | {} | databaseId",
            "POST | /api/v1/database/{id}/subset | {} | datasource_ids",
            "POST | /api/v1/database/invalid-id/subset | {} | databaseId",
            "GET | /api/v1/database/invalid-id/subset/{id}/data | {} | databaseId",
            "HEAD | /api/v1/database/invalid-id/subset/{id}/data | {} | databaseId",
            "PUT | /api/v1/database/{id}/subset/{id} | {} | persist",
            "PUT | /api/v1/database/invalid-id/subset/{id} | {} | databaseId",
            "POST | /api/v1/database/{id}/table | {} | constraints",
            "POST | /api/v1/database/invalid-id/table | {} | databaseId",
            "PUT | /api/v1/database/{id}/table/{id} | {} | is_public",
            "PUT | /api/v1/database/invalid-id/table/{id} | {} | databaseId",
            "DELETE | /api/v1/database/invalid-id/table/{id} | {} | databaseId",
            "GET | /api/v1/database/invalid-id/table/{id}/data | {} | databaseId",
            "HEAD | /api/v1/database/invalid-id/table/{id}/data | {} | databaseId",
            "POST | /api/v1/database/{id}/table/{id}/data | {} | data",
            "POST | /api/v1/database/invalid-id/table/{id}/data | {} | databaseId",
            "POST | /api/v1/database/{id}/table/{id}/data/ingest | {} | data",
            "POST | /api/v1/database/invalid-id/table/{id}/data/ingest | {} | databaseId",
            "PUT | /api/v1/database/{id}/table/{id}/data | {} | keys",
            "PUT | /api/v1/database/invalid-id/table/{id}/data | {} | databaseId",
            "DELETE | /api/v1/database/{id}/table/{id}/data | {} | keys",
            "DELETE | /api/v1/database/invalid-id/table/{id}/data | {} | databaseId",
            "GET | /api/v1/database/invalid-id/table/{id}/history | {} | databaseId",
            "GET | /api/v1/database/invalid-id/table | {} | databaseId",
            "POST | /api/v1/database/{id}/table/{id}/data/import | {} | separator",
            "POST | /api/v1/database/invalid-id/table/{id}/data/import | {} | databaseId",
            "GET | /api/v1/database/invalid-id/table/{id}/statistic | {} | databaseId",
            "GET | /api/v1/database/invalid-id/view | {} | databaseId",
            "POST | /api/v1/database/{id}/view | {} | query",
            "POST | /api/v1/database/invalid-id/view | {} | databaseId",
            "DELETE | /api/v1/database/invalid-id/view/{id} | {} | databaseId",
            "GET | /api/v1/database/invalid-id/view/{id}/data | {} | databaseId",
            "HEAD | /api/v1/database/invalid-id/view/{id}/data | {} | databaseId",
            "GET | /api/v1/database/invalid-id/view/{id}/statistic | {} | databaseId",
            "POST | /api/v1/upload | {} | file",
            "GET | /api/v1/database/{id}/table/{id}/data?page=three&size=1 | {} | page",
            "POST | /api/v1/database/{id}/table | {\"columns\":[{\"name\":\"sensor\",\"type\":\"varchar\"}]} | columns[0].null_allowed",
            "POST | /api/v1/database/{id}/table | {\"constraints\":{}} | constraints.primary_key",
            "POST | /api/v1/database/{id}/table | {\"constraints\":{\"foreign_keys\":[{}]}} | constraints.foreign_keys[0].referenced_table",
            "POST | /api/v1/database/{id}/table | {\"columns\":[{\"type\":\"unlisted\"}]} | columns[0].type",
            "POST | /api/v1/database/{id}/view | {\"query\":{}} | query.datasource_ids",
            "POST | /api/v1/database/{id}/view | {\"query\":{\"orders\":[{\"column_id\":\"00000000-0000-4000-8000-000000000001\"},{}]}} | query.orders[1].column_id",
            "POST | /api/v1/database/{id}/view | {\"query\":{\"joins\":[{\"conditionals\":[{}]}]}} | query.joins[0].conditionals[0].column_id",
            "POST | /api/v1/database/{id}/table | { | body",
            "PUT | /api/v1/database/{id}/table/{id}/data | {\"keys\":{},\"data\":{\"value\":\"a\"}} | keys",
            "DELETE | /api/v1/database/{id}/table/{id}/data | {\"keys\":{}} | keys",
            "POST | /api/v1/database/{id}/subset | {\"datasource_ids\":[]} | datasource_ids",
            "POST | /api/v1/database/{id}/table | {\"is_public\":1} | is_public",
            "POST | /api/v1/database/{id}/table | {\"columns\":[{\"size\":1.5}]} | columns[0].size",
    })
    void invalidRequest(String method, String path, String body, String expected) throws Exception {
        var request = request(HttpMethod.valueOf(method), path.replace("{id}", ID))
                .accept(MediaType.APPLICATION_JSON).header("Authorization", "Bearer fixture")
                .header("X-DBRepo-Publisher", "student");
        if (path.equals("/api/v1/upload")) request = multipart(path);
        else if (!method.equals("GET") && !method.equals("HEAD")) request.contentType(MediaType.APPLICATION_JSON).content(body);
        var response = mvc.perform(request).andReturn().getResponse();
        assertEquals(400, response.getStatus(), response.getContentAsString());
        if (method.equals("HEAD")) {
            assertEquals(expected, response.getHeader("X-Validation-Field"));
            assertNotNull(response.getHeader("X-Validation-Reason"));
            return;
        }
        var problem = json.readTree(response.getContentAsString());
        assertEquals("BAD_REQUEST", problem.path("status").asText());
        for (var error : problem.path("errors")) {
            if (expected.equals(error.path("field").asText())) {
                assertFalse(error.path("reason").asText().isBlank());
                return;
            }
        }
        fail("Missing field " + expected + " in " + problem);
    }
    @org.junit.jupiter.api.Test
    void varcharWithoutSizeReportsTheColumnBeforeCreation() throws Exception {
        var request = post("/api/v1/database/" + ID + "/table").contentType(MediaType.APPLICATION_JSON).content("""
                {"name":"lab","is_public":true,"is_schema_public":true,
                 "columns":[{"name":"label","type":"varchar","null_allowed":false}],
                 "constraints":{"primary_key":["label"],"checks":[],"uniques":[],"foreign_keys":[]}}
                """);
        var result = mvc.perform(request).andReturn().getResponse();
        assertEquals(400, result.getStatus());
        var error = json.readTree(result.getContentAsString()).get("errors").get(0);
        assertEquals("columns[0].size", error.get("field").asText());
        assertTrue(error.get("reason").asText().contains("required"));
    }

}
