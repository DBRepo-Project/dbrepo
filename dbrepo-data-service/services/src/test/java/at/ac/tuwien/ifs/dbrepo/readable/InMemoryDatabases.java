package at.ac.tuwien.ifs.dbrepo.readable;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.exception.DatabaseNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.exception.RemoteUnavailableException;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Current databases kept in memory, for tests. It can pretend that the Metadata Service is unreachable, and counts
 * how often a snapshot was asked for.
 */
public class InMemoryDatabases implements CurrentDatabases {

    private final Map<UUID, Database> databases = new HashMap<>();
    private boolean unreachable = false;
    private int requests = 0;

    public InMemoryDatabases put(Database database) {
        databases.put(database.getId(), database);
        return this;
    }

    public InMemoryDatabases remove(UUID databaseId) {
        databases.remove(databaseId);
        return this;
    }

    public InMemoryDatabases unreachable(boolean unreachable) {
        this.unreachable = unreachable;
        return this;
    }

    /**
     * @return How many snapshots were asked for.
     */
    public int requests() {
        return requests;
    }

    @Override
    public Database current(UUID databaseId) throws DatabaseNotFoundException, RemoteUnavailableException {
        requests++;
        if (unreachable) {
            throw new RemoteUnavailableException("Metadata Service is unreachable");
        }
        final Database database = databases.get(databaseId);
        if (database == null) {
            throw new DatabaseNotFoundException("Failed to find database");
        }
        return database;
    }
}
