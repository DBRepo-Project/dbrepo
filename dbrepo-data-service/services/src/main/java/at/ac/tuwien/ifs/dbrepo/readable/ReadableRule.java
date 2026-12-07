package at.ac.tuwien.ifs.dbrepo.readable;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.DatabaseAccess;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.View;

import java.util.List;

/**
 * The one rule that decides whether a datasource is readable. It is pure: it reads only its arguments.
 */
final class ReadableRule {

    private ReadableRule() {
    }

    /**
     * A datasource is readable when its Transparency is visible, the caller holds Access (any level) to the database,
     * or the caller is a System user. A missing Transparency counts as hidden. The Transparency of the database does
     * not make its tables or views readable.
     *
     * @param caller   The caller.
     * @param database The snapshot of the database that holds the target, with its Access entries.
     * @param target   The datasource whose Transparency is checked.
     * @return {@code true} when the caller may read the target.
     */
    static boolean decide(Caller caller, Database database, Target target) {
        if (Boolean.TRUE.equals(target.transparency())) {
            return true;
        }
        return switch (caller) {
            case Caller.SystemUser ignored -> true;
            case Caller.Anonymous ignored -> false;
            case Caller.User user -> holdsAccess(database.getAccesses(), user.username());
        };
    }

    private static boolean holdsAccess(List<DatabaseAccess> accesses, String username) {
        return accesses.stream()
                .anyMatch(access -> access.getUsername().equals(username));
    }

    /**
     * What is read: the database itself (for the Query Store), or one of its tables or views.
     */
    sealed interface Target {

        Boolean transparency();

        static Target of(Database database) {
            return new OfDatabase(database.getIsPublic());
        }

        static Target of(Table table) {
            return new OfTable(table.getIsPublic());
        }

        static Target of(View view) {
            return new OfView(view.getIsPublic());
        }

        record OfDatabase(Boolean transparency) implements Target {
        }

        record OfTable(Boolean transparency) implements Target {
        }

        record OfView(Boolean transparency) implements Target {
        }
    }
}
