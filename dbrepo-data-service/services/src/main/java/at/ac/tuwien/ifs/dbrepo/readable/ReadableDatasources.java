package at.ac.tuwien.ifs.dbrepo.readable;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.View;
import at.ac.tuwien.ifs.dbrepo.core.exception.DatabaseNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.exception.MetadataServiceException;
import at.ac.tuwien.ifs.dbrepo.core.exception.NotAllowedException;
import at.ac.tuwien.ifs.dbrepo.core.exception.RemoteUnavailableException;
import at.ac.tuwien.ifs.dbrepo.core.exception.TableNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.exception.ViewNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Decides whether a caller may read the data of a datasource (a table, a view or the subsets of a database), using
 * a fresh metadata snapshot. A missing datasource is reported before a refusal.
 */
@Slf4j
@Service
public class ReadableDatasources {

    private final CurrentDatabases currentDatabases;

    public ReadableDatasources(CurrentDatabases currentDatabases) {
        this.currentDatabases = currentDatabases;
    }

    /**
     * @return The snapshot of the readable table.
     * @throws TableNotFoundException The table is not part of the current database.
     * @throws NotAllowedException    The table is not readable by the caller.
     */
    public TableSnapshot table(Caller caller, UUID databaseId, UUID tableId) throws DatabaseNotFoundException,
            RemoteUnavailableException, MetadataServiceException, TableNotFoundException, NotAllowedException {
        final Database database = currentDatabases.current(databaseId);
        if (!databaseId.equals(database.getId()) || database.getTables() == null) {
            throw new TableNotFoundException("Failed to find table in database");
        }
        final Table table = database.getTables().stream()
                .filter(t -> tableId.equals(t.getId()) && databaseId.equals(t.getDatabaseId()))
                .findFirst()
                .orElseThrow(() -> new TableNotFoundException("Failed to find table in database"));
        if (!ReadableRule.decide(caller, database, ReadableRule.Target.of(table))) {
            log.error("Table {} in database {} is not readable by {}", tableId, databaseId, caller);
            throw new NotAllowedException("Table is not readable");
        }
        return new TableSnapshot(database, table);
    }

    /**
     * @return The snapshot of the readable view.
     * @throws ViewNotFoundException The view is not part of the current database.
     * @throws NotAllowedException   The view is not readable by the caller.
     */
    public ViewSnapshot view(Caller caller, UUID databaseId, UUID viewId) throws DatabaseNotFoundException,
            RemoteUnavailableException, MetadataServiceException, ViewNotFoundException, NotAllowedException {
        final Database database = currentDatabases.current(databaseId);
        if (!databaseId.equals(database.getId()) || database.getViews() == null) {
            throw new ViewNotFoundException("Failed to find view in database");
        }
        final View view = database.getViews().stream()
                .filter(v -> viewId.equals(v.getId()) && databaseId.equals(v.getDatabaseId()))
                .findFirst()
                .orElseThrow(() -> new ViewNotFoundException("Failed to find view in database"));
        if (!ReadableRule.decide(caller, database, ReadableRule.Target.of(view))) {
            log.error("View {} in database {} is not readable by {}", viewId, databaseId, caller);
            throw new NotAllowedException("View is not readable");
        }
        return new ViewSnapshot(database, view);
    }

    /**
     * Admits the caller to the subsets of a database when the database itself is readable. Browsing the Query Store
     * needs nothing more; reading subset data also needs readable sources, see {@link SubsetScope}.
     *
     * @throws NotAllowedException The database is not readable by the caller.
     */
    public SubsetScope subsets(Caller caller, UUID databaseId) throws DatabaseNotFoundException,
            RemoteUnavailableException, MetadataServiceException, NotAllowedException {
        final Database database = currentDatabases.current(databaseId);
        if (!databaseId.equals(database.getId())) {
            throw new DatabaseNotFoundException("Failed to find database");
        }
        if (!ReadableRule.decide(caller, database, ReadableRule.Target.of(database))) {
            log.error("Subsets of database {} are not readable by {}", databaseId, caller);
            throw new NotAllowedException("Subsets are not readable");
        }
        return new SubsetScope(caller, database);
    }
}
