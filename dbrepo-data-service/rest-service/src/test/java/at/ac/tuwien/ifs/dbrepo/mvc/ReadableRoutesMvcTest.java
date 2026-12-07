package at.ac.tuwien.ifs.dbrepo.mvc;

import at.ac.tuwien.ifs.dbrepo.config.RedisContainerConfig;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.View;
import at.ac.tuwien.ifs.dbrepo.core.test.BaseTest;
import at.ac.tuwien.ifs.dbrepo.gateway.MetadataServiceGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Every route that reads datasource data refuses an anonymous caller with 403 when the datasource is hidden.
 */
@AutoConfigureMockMvc
@SpringBootTest
@Testcontainers
public class ReadableRoutesMvcTest extends BaseTest {

    private static final UUID DATABASE_ID = UUID.randomUUID();
    private static final UUID TABLE_ID = UUID.randomUUID();
    private static final UUID VIEW_ID = UUID.randomUUID();
    private static final UUID SUBSET_ID = UUID.randomUUID();

    @Container
    private static RedisContainerConfig.CustomRedisContainer redisContainer = RedisContainerConfig.getContainer();

    @MockitoBean
    private MetadataServiceGateway metadataServiceGateway;

    @Autowired
    private MockMvc mockMvc;

    @BeforeEach
    void hidden() throws Exception {
        when(metadataServiceGateway.getDatabaseById(DATABASE_ID)).thenReturn(Database.builder()
                .id(DATABASE_ID)
                .internalName("hidden_db")
                .isPublic(false)
                .isSchemaPublic(false)
                .container(CONTAINER_1_CACHE)
                .accesses(List.of())
                .tables(List.of(Table.builder().id(TABLE_ID).databaseId(DATABASE_ID).internalName("hidden_rows")
                        .isPublic(false).isSchemaPublic(false).columns(List.of()).build()))
                .views(List.of(View.builder().id(VIEW_ID).databaseId(DATABASE_ID).internalName("hidden_view")
                        .isPublic(false).isSchemaPublic(false).query("SELECT * FROM `hidden_rows`")
                        .columns(List.of()).build()))
                .subsets(List.of())
                .build());
    }

    private void forbidden(RequestBuilder request) throws Exception {
        mockMvc.perform(request).andExpect(status().isForbidden());
    }

    private String table(String route) {
        return "/api/v1/database/" + DATABASE_ID + "/table/" + TABLE_ID + route;
    }

    @Test
    public void tableData_hiddenAnonymous_forbidden() throws Exception {
        forbidden(get(table("/data")).accept(MediaType.APPLICATION_JSON));
    }

    @Test
    public void tableDataCount_hiddenAnonymous_forbidden() throws Exception {
        forbidden(head(table("/data")).accept(MediaType.APPLICATION_JSON));
    }

    @Test
    public void tableHistory_hiddenAnonymous_forbidden() throws Exception {
        forbidden(get(table("/history")).accept(MediaType.APPLICATION_JSON));
    }

    @Test
    public void tableStatistic_hiddenAnonymous_forbidden() throws Exception {
        forbidden(get(table("/statistic")).accept(MediaType.APPLICATION_JSON));
    }

    private String view(String route) {
        return "/api/v1/database/" + DATABASE_ID + "/view/" + VIEW_ID + route;
    }

    @Test
    public void viewData_hiddenAnonymous_forbidden() throws Exception {
        forbidden(get(view("/data")).accept(MediaType.APPLICATION_JSON));
    }

    @Test
    public void viewDataCount_hiddenAnonymous_forbidden() throws Exception {
        forbidden(head(view("/data")).accept(MediaType.APPLICATION_JSON));
    }

    @Test
    public void viewStatistic_hiddenAnonymous_forbidden() throws Exception {
        forbidden(get(view("/statistic")).accept(MediaType.APPLICATION_JSON));
    }

    private String subset(String route) {
        return "/api/v1/database/" + DATABASE_ID + "/subset" + route;
    }

    @Test
    public void subsetList_hiddenAnonymous_forbidden() throws Exception {
        forbidden(get(subset("")).accept(MediaType.APPLICATION_JSON));
    }

    @Test
    public void subsetFind_hiddenAnonymous_forbidden() throws Exception {
        forbidden(get(subset("/" + SUBSET_ID)).accept(MediaType.APPLICATION_JSON));
    }

    /**
     * Creating a subset is not among the routes the security filter opens to anonymous callers, so an anonymous
     * caller is turned away with 401 before the endpoint runs. A signed-in caller without Access reaches the endpoint
     * and is refused with 403.
     */
    @Test
    public void subsetCreate_hidden_anonymousUnauthorized_noAccessForbidden() throws Exception {
        final String body = "{\"datasource_ids\":[\"" + TABLE_ID + "\"],\"columns\":[]}";
        mockMvc.perform(post(subset("")).contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized());
        forbidden(post(subset("")).contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                .content(body).with(user("stranger")));
    }

    @Test
    public void subsetData_hiddenAnonymous_forbidden() throws Exception {
        forbidden(get(subset("/" + SUBSET_ID + "/data")).accept(MediaType.APPLICATION_JSON));
    }

    @Test
    public void subsetDataCount_hiddenAnonymous_forbidden() throws Exception {
        forbidden(head(subset("/" + SUBSET_ID + "/data")).accept(MediaType.APPLICATION_JSON));
    }
}
