package at.ac.tuwien.ifs.dbrepo.tuple;

import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TupleDeleteDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TupleDto;
import at.ac.tuwien.ifs.dbrepo.core.api.database.table.TupleUpdateDto;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.exception.*;
import at.ac.tuwien.ifs.dbrepo.service.StorageService;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.Set;

/**
 * Validates a tuple against the current columns of its table and turns it into a {@link TupleStatement}, the only
 * form in which the Table Service writes tuples.
 *
 * <p>Every value is parsed first (data, then keys, in request order); then every Upload named in a BLOB column is
 * checked to belong to the {@link UploadOwner}. The first problem found is thrown. No database connection and no
 * Upload stream is opened.</p>
 *
 * <p>Errors: {@link TupleMalformedException} for an unknown column, a value that does not fit its column, more
 * DECIMAL fraction digits than the column allows, missing keys, or an update without data;
 * {@link TableMalformedException} when the table's columns are not known; {@link NotAllowedException} when the
 * caller has no upload identity and the tuple names an Upload; {@link StorageNotFoundException} when an Upload is
 * missing or owned by someone else; {@link StorageUnavailableException} when the Storage Service cannot answer.</p>
 */
@Service
public class TupleStatements {

    private final StorageService storageService;

    public TupleStatements(StorageService storageService) {
        this.storageService = storageService;
    }

    public TupleStatement.Insert insert(Database database, Table table, TupleDto tuple, UploadOwner owner)
            throws TupleMalformedException, TableMalformedException, NotAllowedException, StorageNotFoundException,
            StorageUnavailableException {
        return requireUploads(TupleSql.insert(database, table, tuple.getData()), owner);
    }

    public TupleStatement.Update update(Database database, Table table, TupleUpdateDto tuple, UploadOwner owner)
            throws TupleMalformedException, TableMalformedException, NotAllowedException, StorageNotFoundException,
            StorageUnavailableException {
        return requireUploads(TupleSql.update(database, table, tuple.getData(), tuple.getKeys()), owner);
    }

    public TupleStatement.Delete delete(Database database, Table table, TupleDeleteDto tuple, UploadOwner owner)
            throws TupleMalformedException, TableMalformedException, NotAllowedException, StorageNotFoundException,
            StorageUnavailableException {
        return requireUploads(TupleSql.delete(database, table, tuple.getKeys()), owner);
    }

    private <S extends TupleStatement> S requireUploads(S statement, UploadOwner owner) throws NotAllowedException,
            StorageNotFoundException, StorageUnavailableException {
        String ownerId = null;
        Set<String> checked = null;
        for (TupleParameter parameter : statement.parameters()) {
            if (parameter instanceof TupleParameter.Upload upload) {
                if (ownerId == null) {
                    ownerId = owner.id();
                    checked = new HashSet<>();
                }
                if (checked.add(upload.key())) {
                    storageService.requireUploadOwner(upload.key(), ownerId);
                }
            }
        }
        return statement;
    }

}
