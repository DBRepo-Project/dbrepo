package at.ac.tuwien.ifs.dbrepo.readable;

import at.ac.tuwien.ifs.dbrepo.core.api.database.query.SubsetDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Subset;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.View;
import at.ac.tuwien.ifs.dbrepo.core.exception.ColumnNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.exception.ImageNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.exception.NotAllowedException;
import lombok.extern.slf4j.Slf4j;
import org.jooq.Name;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The subsets of one database that a caller may browse in the Query Store. It holds the snapshot that admitted the
 * caller; the checks for reading subset data use that same snapshot and never fetch metadata again.
 */
@Slf4j
public final class SubsetScope {

    private final Caller caller;
    private final Database database;
    private final Predicate<ReadableRule.Target> readable;

    SubsetScope(Caller caller, Database database) {
        this.caller = caller;
        this.database = database;
        this.readable = ReadableRule.forDatabase(caller, database);
    }

    /**
     * @return The database snapshot that admitted the caller.
     */
    public Database database() {
        return database;
    }

    /**
     * Requires that a subset which is about to be created reads only readable tables and views. Both the sources the
     * request names (including joins) and the sources of the normalized query are checked. The request is checked
     * before the query is normalized, so that a request with unreadable sources is refused before anything else
     * about it is reported.
     *
     * @param draft The subset as requested.
     * @param query Normalizes the subset into the query that would be stored and executed.
     * @throws NotAllowedException A source is unknown or not readable, or the query is not understood.
     */
    public void requireDraft(SubsetDto draft, DraftQuery query) throws NotAllowedException, ColumnNotFoundException,
            ImageNotFoundException {
        if (!(caller instanceof Caller.SystemUser)) {
            requireRequestedSources(draft);
        }
        final String normalized = query.normalize(database);
        requireQuerySources(normalized);
    }

    /**
     * Requires that a subset from the Query Store reads only readable tables and views, judged by the query that
     * is executed.
     *
     * @param subset The stored subset.
     * @throws NotAllowedException A source is unknown or not readable, or the query is not understood.
     */
    public void requireStored(Subset subset) throws NotAllowedException {
        requireQuerySources(subset.getQueryNormalized());
    }

    private void requireRequestedSources(SubsetDto draft) throws NotAllowedException {
        if (draft.getDatasourceIds() == null || draft.getDatasourceIds().isEmpty()) {
            throw refused("subset names no source");
        }
        final Set<UUID> sources = new HashSet<>(draft.getDatasourceIds());
        if (draft.getJoins() != null) {
            draft.getJoins().forEach(join -> sources.add(join.getDatasourceId()));
        }
        final List<Table> tables = database.getTables() == null ? List.of() : database.getTables();
        final List<View> views = database.getViews() == null ? List.of() : database.getViews();
        for (UUID source : sources) {
            if (source == null) {
                throw refused("source is missing");
            }
            final boolean readableSource =
                    tables.stream().anyMatch(table ->
                            source.equals(table.getId()) && readable.test(ReadableRule.Target.of(table))) ||
                    views.stream().anyMatch(view ->
                            source.equals(view.getId()) && readable.test(ReadableRule.Target.of(view)));
            if (!readableSource) {
                throw refused("source " + source + " is unknown or not readable");
            }
        }
    }

    private void requireQuerySources(String normalizedQuery) throws NotAllowedException {
        if (caller instanceof Caller.SystemUser) {
            return;
        }
        final Set<Name> sources;
        try {
            sources = SourceExtractor.sources(normalizedQuery);
        } catch (IllegalArgumentException e) {
            throw refused("query is not understood: " + e.getMessage());
        }
        if (sources.isEmpty()) {
            throw refused("query reads no source");
        }
        final List<Table> tables = database.getTables() == null ? List.of() : database.getTables();
        final List<View> views = database.getViews() == null ? List.of() : database.getViews();
        for (Name source : sources) {
            final String[] parts = source.getName();
            if (parts.length > 2 || (parts.length == 2 && !parts[0].equals(database.getInternalName()))) {
                throw refused("query reads from another database");
            }
            final String name = source.last();
            // Preserve case: MariaDB table names can be case-sensitive.
            final boolean readableSource =
                    tables.stream().anyMatch(table ->
                            name.equals(table.getInternalName()) && readable.test(ReadableRule.Target.of(table))) ||
                    views.stream().anyMatch(view ->
                            name.equals(view.getInternalName()) && readable.test(ReadableRule.Target.of(view)));
            if (!readableSource) {
                throw refused("source " + name + " is unknown or not readable");
            }
        }
    }

    private NotAllowedException refused(String reason) {
        log.error("Subset sources in database {} are not readable: {}", database.getId(), reason);
        return new NotAllowedException("Subset sources are unavailable or not readable");
    }

    /**
     * Turns the requested subset into its normalized query, using the scope's database snapshot.
     */
    @FunctionalInterface
    public interface DraftQuery {
        String normalize(Database database) throws ColumnNotFoundException, ImageNotFoundException;
    }
}
