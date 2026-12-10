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
                new AccessEndpoint(null, null, null, null, null),
                new ContainerEndpoint(null, null),
                new DatabaseEndpoint(null, null, null, null, null, null),
                new IdentifierEndpoint(null, null, null, null, null, null, null),
                new ImageEndpoint(null, null),
                new LicenseEndpoint(null, null),
                new MessageEndpoint(null, null),
                new TableEndpoint(null, null, null, null, null),
                new UserEndpoint(null, null),
                new ViewEndpoint(null, null, null, null))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @ParameterizedTest(name = "{0} {1} should identify {3}")
    @CsvSource(delimiter = '|', value = {
            "GET | /api/v1/database/invalid-id/access | {} | databaseId",
            "POST | /api/v1/database/{id}/access/student | {} | type",
            "POST | /api/v1/database/invalid-id/access/student | {} | databaseId",
            "PUT | /api/v1/database/{id}/access/student | {} | type",
            "PUT | /api/v1/database/invalid-id/access/student | {} | databaseId",
            "GET | /api/v1/database/invalid-id/access/student | {} | databaseId",
            "HEAD | /api/v1/database/invalid-id/access/student | {} | databaseId",
            "DELETE | /api/v1/database/invalid-id/access/student | {} | databaseId",
            "POST | /api/v1/container | {} | readonly_password",
            "GET | /api/v1/container/invalid-id | {} | containerId",
            "DELETE | /api/v1/container/invalid-id | {} | containerId",
            "POST | /api/v1/database | {} | container_id",
            "PUT | /api/v1/database/invalid-id/metadata/table | {} | databaseId",
            "PUT | /api/v1/database/invalid-id/metadata/view | {} | databaseId",
            "PUT | /api/v1/database/{id}/visibility | {} | is_dashboard_enabled",
            "PUT | /api/v1/database/invalid-id/visibility | {} | databaseId",
            "PUT | /api/v1/database/{id}/owner | {} | username",
            "PUT | /api/v1/database/invalid-id/owner | {} | databaseId",
            "PUT | /api/v1/database/{id}/image | {\"key\":[]} | key",
            "PUT | /api/v1/database/invalid-id/image | {} | databaseId",
            "GET | /api/v1/database/invalid-id/image | {} | databaseId",
            "GET | /api/v1/database/invalid-id | {} | databaseId",
            "GET | /api/v1/identifier/invalid-id | {} | identifierId",
            "DELETE | /api/v1/identifier/invalid-id | {} | identifierId",
            "PUT | /api/v1/identifier/invalid-id/publish | {} | identifierId",
            "PUT | /api/v1/identifier/{id} | {} | id",
            "PUT | /api/v1/identifier/invalid-id | {} | identifierId",
            "POST | /api/v1/identifier | {} | descriptions",
            "POST | /api/v1/image | {} | default_port",
            "GET | /api/v1/image/invalid-id | {} | imageId",
            "PUT | /api/v1/image/{id} | {} | default_port",
            "PUT | /api/v1/image/invalid-id | {} | imageId",
            "DELETE | /api/v1/image/invalid-id | {} | imageId",
            "GET | /api/v1/message/message/invalid-id | {} | messageId",
            "POST | /api/v1/message | {} | message",
            "PUT | /api/v1/message/{id} | {} | message",
            "PUT | /api/v1/message/invalid-id | {} | messageId",
            "DELETE | /api/v1/message/invalid-id | {} | messageId",
            "GET | /api/v1/database/invalid-id/table | {} | databaseId",
            "PUT | /api/v1/database/invalid-id/table/{id}/statistic | {} | databaseId",
            "PUT | /api/v1/database/{id}/table/{id}/column/{id} | {\"concept_uri\":[]} | concept_uri",
            "PUT | /api/v1/database/invalid-id/table/{id}/column/{id} | {} | databaseId",
            "POST | /api/v1/database/{id}/table | {} | constraints",
            "POST | /api/v1/database/invalid-id/table | {} | databaseId",
            "PUT | /api/v1/database/{id}/table/{id} | {} | is_public",
            "PUT | /api/v1/database/invalid-id/table/{id} | {} | databaseId",
            "GET | /api/v1/database/invalid-id/table/{id} | {} | databaseId",
            "DELETE | /api/v1/database/invalid-id/table/{id} | {} | databaseId",
            "PUT | /api/v1/user/student | {} | theme",
            "PUT | /api/v1/user/student | {\"theme\":\"purple\",\"language\":\"en\"} | theme",
            "PUT | /api/v1/user/student | {\"theme\":\"dark\",\"language\":\"xx\"} | language",
            "PUT | /api/v1/user/student | {\"theme\":\"dark\",\"language\":\"en\",\"orcid\":\"student\"} | orcid",
            "GET | /api/v1/database/invalid-id/view | {} | databaseId",
            "POST | /api/v1/database/{id}/view | {} | query",
            "POST | /api/v1/database/invalid-id/view | {} | databaseId",
            "GET | /api/v1/database/invalid-id/view/{id} | {} | databaseId",
            "DELETE | /api/v1/database/invalid-id/view/{id} | {} | databaseId",
            "PUT | /api/v1/database/{id}/view/{id} | {} | is_public",
            "PUT | /api/v1/database/invalid-id/view/{id} | {} | databaseId",
            "GET | /api/v1/container?limit=0 | {} | limit",
            "GET | /api/v1/database/batch | {} | id",
            "GET | /api/v1/identifier/retrieve | {} | url",
            "GET | /api/v1/identifier/retrieve?url=invalid | {} | url",
            "GET | /api/v1/message?active=unknown | {} | active",
            "POST | /api/v1/database/{id}/table | {\"columns\":[{\"name\":\"sensor\",\"type\":\"varchar\"}]} | columns[0].null_allowed",
            "POST | /api/v1/database/{id}/table | {\"constraints\":{}} | constraints.primary_key",
            "POST | /api/v1/database/{id}/table | {\"constraints\":{\"foreign_keys\":[{}]}} | constraints.foreign_keys[0].referenced_table",
            "POST | /api/v1/database/{id}/table | {\"columns\":[{\"type\":\"unlisted\"}]} | columns[0].type",
            "POST | /api/v1/database/{id}/view | {\"query\":{}} | query.datasource_ids",
            "POST | /api/v1/database/{id}/view | {\"query\":{\"orders\":[{\"column_id\":\"00000000-0000-4000-8000-000000000001\"},{}]}} | query.orders[1].column_id",
            "POST | /api/v1/database/{id}/view | {\"query\":{\"joins\":[{\"conditionals\":[{}]}]}} | query.joins[0].conditionals[0].column_id",
            "POST | /api/v1/database/{id}/table | { | body",
            "POST | /api/v1/identifier | {\"creators\":[{}]} | creators[0].creator_name",
            "PUT | /api/v1/identifier/{id} | {\"related_identifiers\":[{}]} | related_identifiers[0].relation",
            "POST | /api/v1/database | {\"container_id\":\"incorrect\"} | container_id",
            "POST | /api/v1/database/{id}/table | {\"is_public\":1} | is_public",
            "POST | /api/v1/database/{id}/table | {\"columns\":[{\"size\":1.5}]} | columns[0].size",
            "POST | /api/v1/container | {\"privileged_username\":\"shared\",\"readonly_username\":\"shared\"} | readonly_username",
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
    void identifierRejectsImpossibleCalendarDate() throws Exception {
        var request = post("/api/v1/identifier").contentType(MediaType.APPLICATION_JSON).content("""
                {"database_id":"%s","type":"database","titles":[{"title":"lab"}],"publisher":"university",
                 "creators":[{"creator_name":"student"}],"descriptions":[{"description":"experiment"}],
                 "licenses":[],"funders":[],"related_identifiers":[],
                 "publication_year":2025,"publication_month":2,"publication_day":29}
                """.formatted(ID));
        var result = mvc.perform(request).andReturn().getResponse();
        assertEquals(400, result.getStatus());
        var error = json.readTree(result.getContentAsString()).get("errors").get(0);
        assertEquals("publication_day", error.get("field").asText());
        assertTrue(error.get("reason").asText().contains("valid day"));
    }

}
