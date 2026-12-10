package at.ac.tuwien.ifs.dbrepo.readable;

import at.ac.tuwien.ifs.dbrepo.core.api.database.query.JoinDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.query.JoinTypeDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.query.SubsetDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.AccessType;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.DatabaseAccess;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Subset;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.View;
import at.ac.tuwien.ifs.dbrepo.core.exception.DatabaseNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.exception.NotAllowedException;
import at.ac.tuwien.ifs.dbrepo.core.exception.RemoteUnavailableException;
import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.exception.ViewNotFoundException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Characterizes who may read which datasource. Every expected value follows from the rules in GLOSSARY.md and was
 * checked against the endpoint guards this module replaces. The only intended difference: a database whose
 * Transparency is missing ({@code isPublic = null}) used to fail with a NullPointerException on the subset routes and
 * now counts as hidden.
 */
class ReadableDatasourcesTest {

    private static final UUID DATABASE_ID = UUID.randomUUID();
    private static final UUID TABLE_ID = UUID.randomUUID();
    private static final UUID VIEW_ID = UUID.randomUUID();
    private static final String DATABASE = "testdb";
    private static final String TABLE = "rows";
    private static final String VIEW = "rows_view";
    private static final String STORED_QUERY = "SELECT `testdb`.`rows`.`id` FROM `rows` " +
            "FOR SYSTEM_TIME AS OF TIMESTAMP '2025-07-01 09:44:47.000000'";

    private final InMemoryDatabases databases = new InMemoryDatabases();
    private final ReadableDatasources readable = new ReadableDatasources(databases);

    enum Kind {TABLE, VIEW, SUBSET_BROWSE, SUBSET_DRAFT, SUBSET_STORED}

    enum Who {
        ANONYMOUS(new Caller.Anonymous()),
        NO_ACCESS(new Caller.User("stranger")),
        READ(new Caller.User("reader")),
        WRITE_OWN(new Caller.User("own_writer")),
        WRITE_ALL(new Caller.User("all_writer")),
        SYSTEM_USER(new Caller.SystemUser());

        final Caller caller;

        Who(Caller caller) {
            this.caller = caller;
        }

        boolean holdsAccess() {
            return this == READ || this == WRITE_OWN || this == WRITE_ALL;
        }
    }

    static Stream<Arguments> table() {
        final List<Arguments> rows = new ArrayList<>();
        final Boolean[] transparency = {true, false, null};
        for (Kind kind : Kind.values()) {
            for (Boolean datasource : transparency) {
                for (Boolean database : transparency) {
                    for (Who who : Who.values()) {
                        rows.add(Arguments.of(kind, datasource, database, who, expected(kind, datasource, database, who)));
                    }
                }
            }
        }
        return rows.stream();
    }

    /**
     * The rules, written out once more in test terms.
     * Table and view: readable when the datasource is visible, the caller holds Access, or is a System user. The
     * database Transparency does not matter. Subset browse: the same, judged by the database. Subset data: the
     * database condition and every source readable.
     */
    private static boolean expected(Kind kind, Boolean datasource, Boolean database, Who who) {
        final boolean privileged = who.holdsAccess() || who == Who.SYSTEM_USER;
        final boolean sourceReadable = Boolean.TRUE.equals(datasource) || privileged;
        final boolean databaseReadable = Boolean.TRUE.equals(database) || privileged;
        return switch (kind) {
            case TABLE, VIEW -> sourceReadable;
            case SUBSET_BROWSE -> databaseReadable;
            case SUBSET_DRAFT, SUBSET_STORED -> databaseReadable && sourceReadable;
        };
    }

    @ParameterizedTest(name = "{0} datasource={1} database={2} {3} -> readable={4}")
    @MethodSource("table")
    void decides(Kind kind, Boolean datasourceTransparency, Boolean databaseTransparency, Who who, boolean readable)
            throws Exception {
        databases.put(database(databaseTransparency, datasourceTransparency));
        if (readable) {
            assertDoesNotThrow(() -> read(kind, who.caller));
        } else {
            assertThrows(NotAllowedException.class, () -> read(kind, who.caller));
        }
    }

    private void read(Kind kind, Caller caller) throws Exception {
        switch (kind) {
            case TABLE -> {
                final TableSnapshot snapshot = readable.table(caller, DATABASE_ID, TABLE_ID);
                assertEquals(TABLE_ID, snapshot.table().getId());
                assertSame(databases.current(DATABASE_ID), snapshot.database());
            }
            case VIEW -> {
                final ViewSnapshot snapshot = readable.view(caller, DATABASE_ID, VIEW_ID);
                assertEquals(VIEW_ID, snapshot.view().getId());
                assertSame(databases.current(DATABASE_ID), snapshot.database());
            }
            case SUBSET_BROWSE -> assertEquals(DATABASE_ID, readable.subsets(caller, DATABASE_ID).database().getId());
            case SUBSET_DRAFT -> readable.subsets(caller, DATABASE_ID)
                    .requireDraft(draft(TABLE_ID), db -> "SELECT * FROM `" + TABLE + "`");
            case SUBSET_STORED -> readable.subsets(caller, DATABASE_ID).requireStored(stored(STORED_QUERY));
        }
    }

    /* --- Subset sources --- */

    @Test
    void draft_viewSource_followsViewTransparency() throws Exception {
        databases.put(database(true, false));
        final SubsetScope scope = readable.subsets(new Caller.Anonymous(), DATABASE_ID);
        assertThrows(NotAllowedException.class, () -> scope.requireDraft(draft(VIEW_ID), db -> "SELECT * FROM `" + VIEW + "`"));
        final SubsetScope reader = readable.subsets(new Caller.User("reader"), DATABASE_ID);
        assertDoesNotThrow(() -> reader.requireDraft(draft(VIEW_ID), db -> "SELECT * FROM `" + VIEW + "`"));
    }

    @Test
    void mixedSources_needEverySourceReadable() throws Exception {
        final Table hidden = table(UUID.randomUUID(), "hidden_rows", false);
        final Database database = database(true, true);
        database.setTables(List.of(database.getTables().getFirst(), hidden));
        databases.put(database);
        final SubsetScope anonymous = readable.subsets(new Caller.Anonymous(), DATABASE_ID);
        final SubsetDto both = draft(TABLE_ID, hidden.getId());
        final String join = "SELECT * FROM `rows` JOIN `hidden_rows` ON `rows`.`id` = `hidden_rows`.`id`";
        assertThrows(NotAllowedException.class, () -> anonymous.requireDraft(both, db -> "SELECT * FROM `rows`"));
        assertThrows(NotAllowedException.class, () -> anonymous.requireDraft(draft(TABLE_ID), db -> join));
        assertThrows(NotAllowedException.class, () -> anonymous.requireStored(stored(join)));
        final SubsetScope reader = readable.subsets(new Caller.User("reader"), DATABASE_ID);
        assertDoesNotThrow(() -> reader.requireDraft(both, db -> join));
        assertDoesNotThrow(() -> reader.requireStored(stored(join)));
    }

    @Test
    void draft_joinedHiddenSource_isRefused() throws Exception {
        final Table hidden = table(UUID.randomUUID(), "hidden_rows", false);
        final Database database = database(true, true);
        database.setTables(List.of(database.getTables().getFirst(), hidden));
        databases.put(database);
        final SubsetDto draft = draft(TABLE_ID);
        draft.setJoins(Set.of(JoinDto.builder().datasourceId(hidden.getId()).type(JoinTypeDto.INNER)
                .conditionals(Set.of()).build()));
        assertThrows(NotAllowedException.class, () -> readable.subsets(new Caller.Anonymous(), DATABASE_ID)
                .requireDraft(draft, db -> "SELECT * FROM `rows`"));
    }

    @Test
    void draft_checksRequestAndQuery_eachOnItsOwn() throws Exception {
        final Table hidden = table(UUID.randomUUID(), "hidden_rows", false);
        final Database database = database(true, true);
        database.setTables(List.of(database.getTables().getFirst(), hidden));
        databases.put(database);
        final SubsetScope anonymous = readable.subsets(new Caller.Anonymous(), DATABASE_ID);
        /* the request names only visible sources, but the query reads a hidden one */
        assertThrows(NotAllowedException.class, () -> anonymous.requireDraft(draft(TABLE_ID),
                db -> "SELECT * FROM `hidden_rows`"));
        /* the query reads only visible sources, but the request names a hidden one */
        assertThrows(NotAllowedException.class, () -> anonymous.requireDraft(draft(hidden.getId()),
                db -> "SELECT * FROM `rows`"));
    }

    @Test
    void draft_refusedRequest_isNotNormalized() throws Exception {
        databases.put(database(true, false));
        final AtomicInteger normalized = new AtomicInteger();
        assertThrows(NotAllowedException.class, () -> readable.subsets(new Caller.Anonymous(), DATABASE_ID)
                .requireDraft(draft(TABLE_ID), db -> {
                    normalized.incrementAndGet();
                    return "SELECT * FROM `rows`";
                }));
        assertEquals(0, normalized.get());
    }

    @Test
    void draft_isNormalizedWithTheScopeSnapshot() throws Exception {
        final Database database = database(true, true);
        databases.put(database);
        final SubsetScope scope = readable.subsets(new Caller.Anonymous(), DATABASE_ID);
        scope.requireDraft(draft(TABLE_ID), db -> {
            assertSame(database, db);
            return "SELECT * FROM `rows`";
        });
        assertEquals(1, databases.requests());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SELECT * FROM `other`.`rows`", "SELECT * FROM other.rows", "SELECT * FROM `Testdb`.`rows`",
            "SELECT * FROM `a`.`b`.`rows`"})
    void foreignSchemaQualifier_isRefused(String query) throws Exception {
        databases.put(database(true, true));
        final SubsetScope reader = readable.subsets(new Caller.User("reader"), DATABASE_ID);
        assertThrows(NotAllowedException.class, () -> reader.requireStored(stored(query)));
        assertThrows(NotAllowedException.class, () -> reader.requireDraft(draft(TABLE_ID), db -> query));
    }

    @Test
    void ownSchemaQualifier_isReadable() throws Exception {
        databases.put(database(true, true));
        assertDoesNotThrow(() -> readable.subsets(new Caller.Anonymous(), DATABASE_ID)
                .requireStored(stored("SELECT * FROM `testdb`.`rows`")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SELECT * FROM `rows` garbage garbage", "SELECT COUNT(id) FROM `rows`",
            "SELECT * FROM `rows` /* comment */", "", " "})
    void unparseableQuery_isRefused(String query) throws Exception {
        databases.put(database(true, true));
        final SubsetScope reader = readable.subsets(new Caller.User("reader"), DATABASE_ID);
        assertThrows(NotAllowedException.class, () -> reader.requireStored(stored(query)));
        assertThrows(NotAllowedException.class, () -> reader.requireDraft(draft(TABLE_ID), db -> query));
    }

    @Test
    void missingQuery_isRefused() throws Exception {
        databases.put(database(true, true));
        assertThrows(NotAllowedException.class, () -> readable.subsets(new Caller.User("reader"), DATABASE_ID)
                .requireStored(stored(null)));
    }

    @Test
    void emptySources_areRefused() throws Exception {
        databases.put(database(true, true));
        final SubsetScope reader = readable.subsets(new Caller.User("reader"), DATABASE_ID);
        assertThrows(NotAllowedException.class, () -> reader.requireStored(stored("SELECT 1")));
        assertThrows(NotAllowedException.class, () -> reader.requireDraft(draft(), db -> "SELECT * FROM `rows`"));
        final SubsetDto none = draft();
        none.setDatasourceIds(null);
        assertThrows(NotAllowedException.class, () -> reader.requireDraft(none, db -> "SELECT * FROM `rows`"));
        assertThrows(NotAllowedException.class, () -> reader.requireDraft(draft(TABLE_ID), db -> "SELECT 1"));
    }

    @Test
    void unknownSources_areRefused() throws Exception {
        databases.put(database(true, true));
        final SubsetScope reader = readable.subsets(new Caller.User("reader"), DATABASE_ID);
        assertThrows(NotAllowedException.class, () -> reader.requireStored(stored("SELECT * FROM `missing`")));
        assertThrows(NotAllowedException.class, () -> reader.requireStored(stored("SELECT * FROM `ROWS`")));
        assertThrows(NotAllowedException.class, () -> reader.requireDraft(draft(UUID.randomUUID()),
                db -> "SELECT * FROM `rows`"));
    }

    @Test
    void systemUser_skipsSourceParsing() throws Exception {
        databases.put(database(false, false));
        final SubsetScope system = readable.subsets(new Caller.SystemUser(), DATABASE_ID);
        assertDoesNotThrow(() -> system.requireStored(stored("SELECT * FROM `other`.`secret` garbage")));
        assertDoesNotThrow(() -> system.requireStored(stored(null)));
        final AtomicInteger normalized = new AtomicInteger();
        assertDoesNotThrow(() -> system.requireDraft(draft(), db -> {
            normalized.incrementAndGet();
            return "SELECT 1";
        }));
        /* the query is still normalized for a System user, so normalization errors are still reported */
        assertEquals(1, normalized.get());
    }

    @Test
    void storedCheck_usesTheScopeSnapshot() throws Exception {
        final Database database = database(true, true);
        databases.put(database);
        final SubsetScope scope = readable.subsets(new Caller.Anonymous(), DATABASE_ID);
        /* the table becomes hidden after the scope was opened: the scope keeps judging its own snapshot */
        databases.put(database(true, false));
        assertDoesNotThrow(() -> scope.requireStored(stored(STORED_QUERY)));
        assertEquals(1, databases.requests());
    }

    /* --- Missing datasources and an unreachable Metadata Service --- */

    @ParameterizedTest
    @EnumSource(Kind.class)
    void missingDatabase_isNotFound(Kind kind) {
        assertThrows(DatabaseNotFoundException.class, () -> read(kind, new Caller.Anonymous()));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void unreachableMetadataService_isReported(Kind kind) {
        databases.put(database(true, true)).unreachable(true);
        assertThrows(RemoteUnavailableException.class, () -> read(kind, new Caller.SystemUser()));
    }

    @Test
    void missingTable_isNotFoundBeforeRefusal() {
        final Database database = database(false, false);
        database.setTables(List.of());
        databases.put(database);
        assertThrows(TableNotFoundException.class, () -> readable.table(new Caller.Anonymous(), DATABASE_ID, TABLE_ID));
        database.setTables(null);
        assertThrows(TableNotFoundException.class, () -> readable.table(new Caller.Anonymous(), DATABASE_ID, TABLE_ID));
    }

    @Test
    void missingView_isNotFoundBeforeRefusal() {
        final Database database = database(false, false);
        database.setViews(List.of());
        databases.put(database);
        assertThrows(ViewNotFoundException.class, () -> readable.view(new Caller.Anonymous(), DATABASE_ID, VIEW_ID));
        database.setViews(null);
        assertThrows(ViewNotFoundException.class, () -> readable.view(new Caller.Anonymous(), DATABASE_ID, VIEW_ID));
    }

    @Test
    void datasourceOfAnotherDatabase_isNotFound() {
        final Database database = database(true, true);
        database.getTables().getFirst().setDatabaseId(UUID.randomUUID());
        database.getViews().getFirst().setDatabaseId(null);
        databases.put(database);
        assertThrows(TableNotFoundException.class, () -> readable.table(new Caller.SystemUser(), DATABASE_ID, TABLE_ID));
        assertThrows(ViewNotFoundException.class, () -> readable.view(new Caller.SystemUser(), DATABASE_ID, VIEW_ID));
    }

    @Test
    void snapshotOfAnotherDatabase_isNotFound() {
        final UUID otherId = UUID.randomUUID();
        final Database other = database(true, true);
        other.setId(UUID.randomUUID());
        /* the Metadata Service answers the request for otherId with a different database */
        final ReadableDatasources confused = new ReadableDatasources(id -> other);
        assertThrows(TableNotFoundException.class, () -> confused.table(new Caller.SystemUser(), otherId, TABLE_ID));
        assertThrows(ViewNotFoundException.class, () -> confused.view(new Caller.SystemUser(), otherId, VIEW_ID));
        assertThrows(DatabaseNotFoundException.class, () -> confused.subsets(new Caller.SystemUser(), otherId));
    }

    @Test
    void missingAccessesOrSources_failClosed() throws Exception {
        final Database noAccesses = database(false, false);
        noAccesses.setAccesses(null);
        databases.put(noAccesses);
        final Caller reader = new Caller.User("reader");
        assertThrows(NotAllowedException.class, () -> readable.table(reader, DATABASE_ID, TABLE_ID));
        assertThrows(NotAllowedException.class, () -> readable.view(reader, DATABASE_ID, VIEW_ID));
        assertThrows(NotAllowedException.class, () -> readable.subsets(reader, DATABASE_ID));

        final Database noSources = database(true, true);
        noSources.setTables(null);
        noSources.setViews(null);
        databases.put(noSources);
        final SubsetScope scope = readable.subsets(reader, DATABASE_ID);
        assertThrows(NotAllowedException.class, () -> scope.requireDraft(draft(TABLE_ID), db -> "SELECT * FROM `rows`"));
        assertThrows(NotAllowedException.class, () -> scope.requireStored(stored(STORED_QUERY)));

        final SubsetDto nullSourceId = SubsetDto.builder().datasourceIds(Collections.singleton(null)).columns(Set.of()).build();
        assertThrows(NotAllowedException.class, () -> scope.requireDraft(nullSourceId, db -> "SELECT * FROM `rows`"));
    }

    @Test
    void eachDecision_fetchesOneSnapshot() throws Exception {
        databases.put(database(true, true));
        readable.table(new Caller.Anonymous(), DATABASE_ID, TABLE_ID);
        assertEquals(1, databases.requests());
        readable.view(new Caller.Anonymous(), DATABASE_ID, VIEW_ID);
        assertEquals(2, databases.requests());
        final SubsetScope scope = readable.subsets(new Caller.Anonymous(), DATABASE_ID);
        scope.requireDraft(draft(TABLE_ID), db -> "SELECT * FROM `rows`");
        scope.requireStored(stored(STORED_QUERY));
        assertEquals(3, databases.requests());
    }

    /* --- Caller --- */

    @Test
    void caller_fromPrincipal() {
        assertEquals(new Caller.Anonymous(), Caller.of(null));
        assertEquals(new Caller.User("reader"), Caller.of(principal("reader")));
        assertEquals(new Caller.SystemUser(), Caller.of(principal("admin", "system")));
        final Jwt withoutUsername = Jwt.withTokenValue("token").header("alg", "RS256").subject("client").build();
        assertEquals(new Caller.Anonymous(), Caller.of(new JwtAuthenticationToken(withoutUsername)));
    }

    private static UsernamePasswordAuthenticationToken principal(String username, String... roles) {
        final List<SimpleGrantedAuthority> authorities = Arrays.stream(roles).map(SimpleGrantedAuthority::new).toList();
        return new UsernamePasswordAuthenticationToken(new User(username, "password", authorities), "password",
                authorities);
    }

    /* --- Fixtures --- */

    private static Database database(Boolean databaseTransparency, Boolean datasourceTransparency) {
        return Database.builder()
                .id(DATABASE_ID)
                .internalName(DATABASE)
                .isPublic(databaseTransparency)
                .isSchemaPublic(true)
                .accesses(List.of(access("reader", AccessType.READ), access("own_writer", AccessType.WRITE_OWN),
                        access("all_writer", AccessType.WRITE_ALL)))
                .tables(new ArrayList<>(List.of(table(TABLE_ID, TABLE, datasourceTransparency))))
                .views(new ArrayList<>(List.of(View.builder().id(VIEW_ID).databaseId(DATABASE_ID).internalName(VIEW)
                        .isPublic(datasourceTransparency).query("SELECT * FROM `rows`").build())))
                .subsets(List.of())
                .build();
    }

    private static Table table(UUID id, String internalName, Boolean transparency) {
        return Table.builder().id(id).databaseId(DATABASE_ID).internalName(internalName).isPublic(transparency).build();
    }

    private static DatabaseAccess access(String username, AccessType type) {
        return DatabaseAccess.builder().username(username).type(type).build();
    }

    private static SubsetDto draft(UUID... sources) {
        return SubsetDto.builder().datasourceIds(Set.of(sources)).columns(Set.of()).build();
    }

    private static Subset stored(String queryNormalized) {
        return Subset.builder().id(UUID.randomUUID()).databaseId(DATABASE_ID).queryNormalized(queryNormalized).build();
    }
}
