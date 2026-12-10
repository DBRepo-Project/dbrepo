package at.ac.tuwien.ifs.dbrepo.readable;

import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.DatabaseAccess;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.Table;
import at.ac.tuwien.ifs.dbrepo.core.entity.cache.View;

import java.util.List;
import java.util.function.Predicate;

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
        return Boolean.TRUE.equals(target.transparency()) || isPrivileged(caller, database);
    }

    /**
     * Evaluates the caller-and-database half of the rule lazily and at most once, so checking multiple sources in the
     * same database snapshot does not rescan {@link Database#getAccesses()}.
     */
    static Predicate<Target> forDatabase(Caller caller, Database database) {
        return new Predicate<>() {
            private Boolean privileged;

            @Override
            public boolean test(Target target) {
                if (Boolean.TRUE.equals(target.transparency())) {
                    return true;
                }
                if (privileged == null) {
                    privileged = isPrivileged(caller, database);
                }
                return privileged;
            }
        };
    }

    private static boolean isPrivileged(Caller caller, Database database) {
        return switch (caller) {
            case Caller.SystemUser() -> true;
            case Caller.Anonymous() -> false;
            case Caller.User(String username) -> holdsAccess(database.getAccesses(), username);
        };
    }

    private static boolean holdsAccess(List<DatabaseAccess> accesses, String username) {
        return accesses != null && username != null && accesses.stream()
                .anyMatch(access -> access != null && username.equals(access.getUsername()));
    }

    /**
     * What is read: the database itself (for the Query Store), or one of its tables or views.
     */
    record Target(Boolean transparency) {

        static Target of(Database database) {
            return new Target(database.getIsPublic());
        }

        static Target of(Table table) {
            return new Target(table.getIsPublic());
        }

        static Target of(View view) {
            return new Target(view.getIsPublic());
        }
    }
}
