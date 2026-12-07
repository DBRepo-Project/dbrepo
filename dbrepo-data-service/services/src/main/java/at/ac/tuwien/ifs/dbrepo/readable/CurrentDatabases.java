package at.ac.tuwien.ifs.dbrepo.readable;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.exception.DatabaseNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.exception.MetadataServiceException;
import at.ac.tuwien.ifs.dbrepo.core.exception.RemoteUnavailableException;

import java.util.UUID;

/**
 * Where the current metadata of a database comes from. Every call returns a fresh snapshot: deciding whether a
 * datasource is readable must never use cached Transparency or Access.
 */
public interface CurrentDatabases {

    Database current(UUID databaseId) throws DatabaseNotFoundException, RemoteUnavailableException,
            MetadataServiceException;
}
