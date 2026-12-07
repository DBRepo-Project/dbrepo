package at.ac.tuwien.ifs.dbrepo.readable;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;

/**
 * The exact metadata snapshot that found the table readable. Read the table with it, not with other metadata.
 */
public record TableSnapshot(Database database, Table table) {
}
