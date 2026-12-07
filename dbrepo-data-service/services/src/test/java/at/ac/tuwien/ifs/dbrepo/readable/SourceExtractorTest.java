package at.ac.tuwien.ifs.dbrepo.readable;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.AccessType;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.DatabaseAccess;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Subset;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.View;
import at.ac.tuwien.ifs.dbrepo.core.exception.NotAllowedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Which sources a stored subset query reads, and which queries are not understood. Each query is judged for an
 * anonymous caller on a visible database, through {@link SubsetScope#requireStored(Subset)}.
 */
class SourceExtractorTest {

    private final Database database = Database.builder().id(UUID.randomUUID()).internalName("testdb").isPublic(true)
            .accesses(List.of())
            .tables(List.of(table("public_rows", true), table("secret", false), table("Secret", true),
                    table("we`ird", true)))
            .views(List.of(View.builder().id(UUID.randomUUID()).internalName("public_view")
                            .isPublic(true).query("SELECT * FROM secret").build(),
                    View.builder().id(UUID.randomUUID()).internalName("private_view")
                            .isPublic(false).query("SELECT * FROM public_rows").build())).build();

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT id FROM public_rows",
            "SELECT id FROM `testdb`.`public_rows`",
            "SELECT a.id FROM public_rows a JOIN Secret b ON a.id = b.id",
            "SELECT * FROM (SELECT * FROM public_rows) a",
            "SELECT * FROM public_rows WHERE EXISTS (SELECT 1 FROM Secret)",
            "SELECT * FROM public_rows UNION SELECT * FROM Secret",
            "SELECT * FROM public_rows WHERE id IN (1, 2) AND (id = 1 OR id = 2)",
            "SELECT * FROM public_rows FOR SYSTEM_TIME AS OF TIMESTAMP '2025-07-01 09:44:47.000000'",
            "SELECT * FROM public_rows FOR SYSTEM_TIME AS OF TIMESTAMP '2025-07-01 09:44:47' JOIN Secret ON public_rows.id = Secret.id",
            "SELECT 'FOR SYSTEM_TIME AS OF TIMESTAMP ''2025-07-01 09:44:47''', '/*!', '/*M!', '--' FROM public_rows",
            "SELECT * FROM `we``ird`",
            "SELECT * FROM public_view",
            "SELECT * FROM Secret;"
    })
    void readableSources_succeed(String query) {
        assertDoesNotThrow(() -> anonymous().requireStored(stored(query)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM secret",
            "SELECT * FROM private_view",
            "SELECT * FROM public_rows JOIN secret ON public_rows.id = secret.id",
            "SELECT * FROM (SELECT * FROM secret) a",
            "SELECT (SELECT id FROM secret) FROM public_rows",
            "SELECT * FROM public_rows WHERE EXISTS (SELECT 1 FROM secret)",
            "SELECT * FROM public_rows UNION SELECT * FROM secret",
            "SELECT * FROM other.public_rows",
            "SELECT * FROM `other`.`public_rows`",
            "SELECT * FROM `Testdb`.`public_rows`",
            "SELECT * FROM `testdb`.`secret`",
            "SELECT * FROM PUBLIC_ROWS",
            "SELECT * FROM missing",
            "SELECT 1",
            "SELECT * FROM public_rows; SELECT * FROM secret",
            "SELECT * FROM public_rows garbage garbage",
            "SELECT * INTO OUTFILE '/tmp/out' FROM public_rows",
            "SELECT * FROM public_rows INTO DUMPFILE '/tmp/out'",
            "SELECT LOAD_FILE('/etc/passwd') FROM public_rows",
            "SELECT testdb.custom(id) FROM public_rows",
            "SELECT custom(id) FROM public_rows",
            "SELECT SLEEP(1) FROM public_rows",
            "SELECT COUNT(id) FROM public_rows",
            "SELECT COUNT (id) FROM public_rows",
            "SELECT SUM (id) FROM public_rows",
            "SELECT MIN (id) FROM public_rows",
            "SELECT MAX (id) FROM public_rows",
            "SELECT UPPER(name) FROM public_rows",
            "SELECT NEXT VALUE FOR other.seq FROM public_rows",
            "SELECT NEXTVAL(other.seq) FROM public_rows",
            "SELECT * FROM public_rows FOR UPDATE",
            "SELECT * FROM public_rows LOCK IN SHARE MODE",
            "SELECT * FROM public_rows /*!50000 JOIN secret ON 1=1 */",
            "SELECT * FROM public_rows /*M! JOIN secret ON 1=1 */",
            "SELECT * FROM public_rows /* FOR SYSTEM_TIME AS OF TIMESTAMP '2025-07-01 09:44:47' */",
            "SELECT SLEEP/**/(1) FROM public_rows",
            "SELECT * FROM public_rows -- hidden\n JOIN secret ON 1=1",
            "SELECT * FROM public_rows # hidden\n JOIN secret ON 1=1",
            "SELECT * FROM public_rows FOR SYSTEM_TIME ALL",
            "SELECT * FROM public_rows FOR SYSTEM_TIME AS OF TIMESTAMP custom()",
            "SELECT * FROM public_rows FOR SYSTEM_TIME AS OF TIMESTAMP '2025-07-01 09:44:47' JOIN secret ON 1=1",
            "SELECT 'a\\' FROM public_rows",
            "SELECT 'a\\\\' FROM public_rows",
            "SELECT 'unterminated FROM public_rows",
            "SELECT * FROM \"public_rows\"",
            "SELECT @variable FROM public_rows"
    })
    void unreadableOrUnsupportedSources_fail(String query) {
        assertThrows(NotAllowedException.class, () -> anonymous().requireStored(stored(query)));
    }

    @Test
    void databaseAccessDoesNotAllowForeignOrUnknownSources() {
        database.setAccesses(List.of(DatabaseAccess.builder().username("reader").type(AccessType.READ).build()));
        final SubsetScope reader = new SubsetScope(new Caller.User("reader"), database);
        assertDoesNotThrow(() -> reader.requireStored(stored("SELECT * FROM secret")));
        assertThrows(NotAllowedException.class, () -> reader.requireStored(stored("SELECT * FROM other.public_rows")));
        assertThrows(NotAllowedException.class, () -> reader.requireStored(stored("SELECT * FROM missing")));
    }

    @Test
    void sources_areTheTableReferences() {
        assertEquals(Set.of("public_rows", "Secret"),
                names("SELECT a.id FROM public_rows a JOIN Secret b ON a.id = b.id"));
        assertEquals(Set.of("public_rows", "secret"),
                names("SELECT * FROM public_rows WHERE EXISTS (SELECT 1 FROM secret)"));
        assertEquals(Set.of("testdb.public_rows"), names("SELECT `testdb`.`public_rows`.`id` FROM `testdb`.`public_rows` " +
                "FOR SYSTEM_TIME AS OF TIMESTAMP '2025-07-01 09:44:47.000000'"));
        assertEquals(Set.of(), names("SELECT 1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SELECT * FROM public_rows garbage garbage", "SELECT SLEEP(1) FROM public_rows",
            "SELECT * FROM public_rows FOR UPDATE", "SELECT * FROM public_rows -- hidden"})
    void notUnderstood_isRejected(String query) {
        assertThrows(IllegalArgumentException.class, () -> SourceExtractor.sources(query));
    }

    private Set<String> names(String query) {
        return SourceExtractor.sources(query).stream()
                .map(name -> String.join(".", name.getName()))
                .collect(Collectors.toSet());
    }

    private SubsetScope anonymous() {
        return new SubsetScope(new Caller.Anonymous(), database);
    }

    private static Subset stored(String query) {
        return Subset.builder().queryNormalized(query).build();
    }

    private static Table table(String name, boolean isPublic) {
        return Table.builder().id(UUID.randomUUID()).internalName(name).isPublic(isPublic).build();
    }
}
