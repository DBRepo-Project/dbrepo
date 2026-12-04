package at.ac.tuwien.ifs.dbrepo.mvc;

import at.ac.tuwien.ifs.dbrepo.cache.DatabaseCacheRepository;
import at.ac.tuwien.ifs.dbrepo.core.api.database.DatabaseBriefDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.Identifier;
import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.IdentifierStatusType;
import at.ac.tuwien.ifs.dbrepo.core.entity.identifier.IdentifierType;
import at.ac.tuwien.ifs.dbrepo.core.test.BaseTest;
import at.ac.tuwien.ifs.dbrepo.endpoints.IdentifierEndpoint;
import at.ac.tuwien.ifs.dbrepo.metadata.ContainerRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.IdentifierRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.LicenseRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class DraftCitationDeletionTest extends BaseTest {

    @Autowired private IdentifierEndpoint identifiers;
    @Autowired private IdentifierRepository records;
    @Autowired private ContainerRepository containers;
    @Autowired private DatabaseRepository databases;
    @Autowired private LicenseRepository licenses;

    @MockitoBean private DatabaseCacheRepository cache;
    @MockitoBean(name = "searchServiceRestTemplate") private RestTemplate search;

    @ParameterizedTest
    @EnumSource(IdentifierType.class)
    @WithMockUser(username = USER_1_USERNAME, authorities = "delete-identifier")
    void deletingDraftCommits(IdentifierType type) throws Exception {
        deleteDraft(switch (type) {
            case DATABASE -> IDENTIFIER_1;
            case SUBSET -> IDENTIFIER_2;
            case VIEW -> IDENTIFIER_3;
            case TABLE -> IDENTIFIER_4;
        });
    }

    private void deleteDraft(Identifier draft) throws Exception {
        draft.setStatus(IdentifierStatusType.DRAFT);
        licenses.save(LICENSE_1);
        containers.save(CONTAINER_1);
        databases.saveAndFlush(DATABASE_1);
        when(search.exchange(anyString(), eq(HttpMethod.PUT), any(HttpEntity.class), eq(DatabaseBriefDto.class)))
                .thenReturn(ResponseEntity.accepted().body(DATABASE_1_BRIEF_DTO));

        final long count = records.count();
        assertEquals(HttpStatus.ACCEPTED, identifiers.delete(draft.getId()).getStatusCode());
        assertFalse(records.existsById(draft.getId()));
        assertEquals(count - 1, records.count());
    }
}
