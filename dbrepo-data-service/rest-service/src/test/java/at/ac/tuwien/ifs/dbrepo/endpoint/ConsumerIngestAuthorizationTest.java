package at.ac.tuwien.ifs.dbrepo.endpoint;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.*;
import at.ac.tuwien.ifs.dbrepo.gateway.MetadataServiceGateway;
import at.ac.tuwien.ifs.dbrepo.service.TableService;
import at.ac.tuwien.ifs.dbrepo.tuple.TupleParameter;
import at.ac.tuwien.ifs.dbrepo.tuple.TupleStatement;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ConsumerIngestAuthorizationTest {
    @Autowired MockMvc mvc;
    @MockitoBean MetadataServiceGateway gateway;
    @MockitoBean at.ac.tuwien.ifs.dbrepo.gateway.KeycloakGateway keycloakGateway;
    @MockitoBean TableService tableService;
    private final UUID databaseId=UUID.randomUUID(), tableId=UUID.randomUUID();
    private Database database;
    private String path;

    @BeforeEach void prepare() throws Exception {
        Table table=Table.builder().id(tableId).databaseId(databaseId).ownedBy("publisher").internalName("t")
                .columns(List.of(Column.builder().internalName("id").columnType(ColumnType.INT).build(),
                        Column.builder().internalName("amount").columnType(ColumnType.DECIMAL).size(38L).d(20L).build()))
                .build();
        database=Database.builder().id(databaseId).internalName("d").tables(List.of(table)).accesses(List.of(
                DatabaseAccess.builder().username("publisher").type(AccessType.WRITE_OWN).build())).build();
        when(gateway.getDatabaseById(databaseId)).thenReturn(database);
        path="/api/v1/database/"+databaseId+"/table/"+tableId+"/data/ingest";
    }

    @Test @WithMockUser(authorities="system")
    void workerUsesCurrentPublisherGrantAndHonorsRevocation() throws Exception {
        mvc.perform(post(path).header("X-DBRepo-Publisher","publisher").contentType(MediaType.APPLICATION_JSON)
                .content("{\"data\":{\"id\":1}}")).andExpect(status().isCreated());
        database.setAccesses(List.of(DatabaseAccess.builder().username("publisher").type(AccessType.READ).build()));
        mvc.perform(post(path).header("X-DBRepo-Publisher","publisher").contentType(MediaType.APPLICATION_JSON)
                .content("{\"data\":{\"id\":2}}")).andExpect(status().isForbidden());
        verify(tableService,times(1)).createTuple(any());
    }

    @Test @WithMockUser(authorities="system")
    void workerCannotWriteForAnUnrelatedPublisher() throws Exception {
        mvc.perform(post(path).header("X-DBRepo-Publisher","unrelated").contentType(MediaType.APPLICATION_JSON)
                .content("{\"data\":{\"id\":1}}")).andExpect(status().isForbidden());
        verifyNoInteractions(tableService);
    }

    @Test @WithMockUser(username="publisher",authorities="insert-table-data")
    void ordinaryWriterCannotAssertAnIngestionIdentity() throws Exception {
        mvc.perform(post(path).header("X-DBRepo-Publisher","publisher").contentType(MediaType.APPLICATION_JSON)
                .content("{\"data\":{\"id\":1}}")).andExpect(status().isUnauthorized());
        verifyNoInteractions(tableService);
    }

    @Test @WithMockUser(authorities="system")
    void unidentifiedPublisherIsRejected() throws Exception {
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"data\":{\"id\":1}}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(tableService);
    }

    @Test @WithMockUser(authorities="system")
    void tableMustBelongToTheRequestedDatabase() throws Exception {
        database.setTables(List.of());
        mvc.perform(post(path).header("X-DBRepo-Publisher","publisher").contentType(MediaType.APPLICATION_JSON)
                .content("{\"data\":{\"id\":1}}")).andExpect(status().isNotFound());
        verifyNoInteractions(tableService);
    }

    @Test @WithMockUser(authorities="system")
    void tupleThatDoesNotFitTheColumnsIsRefusedWithTupleCode() throws Exception {
        for (String tuple : List.of("{\"data\":{\"nope\":1}}", "{\"data\":{\"id\":1.5}}",
                "{\"data\":{\"amount\":0.123456789012345678901}}")) {
            mvc.perform(post(path).header("X-DBRepo-Publisher","publisher").contentType(MediaType.APPLICATION_JSON)
                            .content(tuple))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("error.tuple.invalid"));
        }
        verifyNoInteractions(tableService);
    }

    @Test @WithMockUser(authorities="system")
    void jsonNumbersKeepEveryDigit() throws Exception {
        mvc.perform(post(path).header("X-DBRepo-Publisher","publisher").contentType(MediaType.APPLICATION_JSON)
                .content("{\"data\":{\"id\":1,\"amount\":123456789012345678.12345678901234567890}}"))
                .andExpect(status().isCreated());
        ArgumentCaptor<TupleStatement.Insert> statement = ArgumentCaptor.forClass(TupleStatement.Insert.class);
        verify(tableService).createTuple(statement.capture());
        assertEquals(new TupleParameter.Decimal(new BigDecimal("123456789012345678.12345678901234567890")),
                statement.getValue().parameters().get(1));
    }

    @Test @WithMockUser(username="publisher",authorities={"insert-table-data","delete-table-data"})
    void restWriteEndpointsRejectMalformedTuplesWithTupleCode() throws Exception {
        String dataPath="/api/v1/database/"+databaseId+"/table/"+tableId+"/data";
        mvc.perform(post(dataPath).contentType(MediaType.APPLICATION_JSON).content("{\"data\":{\"id\":1.5}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("error.tuple.invalid"));
        mvc.perform(put(dataPath).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"data\":{\"amount\":0.123456789012345678901},\"keys\":{\"id\":1}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("error.tuple.invalid"));
        mvc.perform(delete(dataPath).contentType(MediaType.APPLICATION_JSON).content("{\"keys\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("error.tuple.invalid"));
        verifyNoInteractions(tableService);
    }
}
