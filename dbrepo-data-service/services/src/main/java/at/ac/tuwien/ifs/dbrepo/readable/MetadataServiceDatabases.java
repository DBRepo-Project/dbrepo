package at.ac.tuwien.ifs.dbrepo.readable;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.exception.DatabaseNotFoundException;
import at.ac.tuwien.ifs.dbrepo.core.exception.MetadataServiceException;
import at.ac.tuwien.ifs.dbrepo.core.exception.RemoteUnavailableException;
import at.ac.tuwien.ifs.dbrepo.gateway.MetadataServiceGateway;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Asks the Metadata Service for every snapshot. The gateway has no cache, unlike the data service's own metadata
 * cache, which must not be used here.
 */
@Component
public class MetadataServiceDatabases implements CurrentDatabases {

    private final MetadataServiceGateway metadataServiceGateway;

    public MetadataServiceDatabases(MetadataServiceGateway metadataServiceGateway) {
        this.metadataServiceGateway = metadataServiceGateway;
    }

    @Override
    public Database current(UUID databaseId) throws DatabaseNotFoundException, RemoteUnavailableException,
            MetadataServiceException {
        return metadataServiceGateway.getDatabaseById(databaseId);
    }
}
