package at.ac.tuwien.ifs.dbrepo.readable;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.View;

/**
 * The exact metadata snapshot that found the view readable. Read the view with it, not with other metadata.
 */
public record ViewSnapshot(Database database, View view) {
}
