package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.core.api.replication.DataReplicationDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.DatabaseNotificationDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.DatabaseBootstrapDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.TableDeleteNotificationDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.TableNotificationDto;
import at.ac.tuwien.ifs.dbrepo.core.api.replication.ViewNotificationDto;
import at.ac.tuwien.ifs.dbrepo.service.outbox.ReplicationOutboxEntry;
import org.springframework.http.HttpMethod;

import java.util.List;
import java.util.UUID;

public interface ReplicationService {

    /** Drain in-process deliveries and prevent any new one during the fence transition. */
    void withDeliveryBarrier(Runnable transition);

    <T> T duringDelivery(java.util.function.Supplier<T> action);

    UUID prepareDatabase(UUID databaseId, String targetSite);

    List<UUID> bootstrapDatabase(DatabaseBootstrapDto request);

    int replicateDatabase(DatabaseNotificationDto notification);

    int replicateTable(TableNotificationDto notification);

    int replicateTableDelete(TableDeleteNotificationDto notification);

    int replicateView(ViewNotificationDto notification);

    int replicateData(DataReplicationDto request, HttpMethod method);

    DatabaseSynchronisationResult synchroniseDatabase(UUID databaseId, int pageSize);

    DataSynchronisationResult synchroniseData(UUID databaseId, UUID tableId, int pageSize);

    List<ReplicationOutboxEntry> findOutboxEntries();

    int retryDueOutboxEntries();

    boolean retryOutboxEntry(UUID id);
}
