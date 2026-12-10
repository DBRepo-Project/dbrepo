package at.ac.tuwien.ifs.dbrepo.readable;

import at.ac.tuwien.ifs.dbrepo.utils.AuthUtil;

import java.security.Principal;

/**
 * Who asks to read a datasource: nobody signed in, a user (who may hold Access to the database), or a System user.
 */
public sealed interface Caller permits Caller.Anonymous, Caller.User, Caller.SystemUser {

    /**
     * The only place where the authenticated principal is turned into a caller. A non-system principal without a
     * username cannot match any Access grant, so it is treated as anonymous: public datasources remain readable and
     * hidden ones fail closed with 403.
     *
     * @param principal The principal of the request, or {@code null} when nobody is signed in.
     * @return The caller.
     */
    static Caller of(Principal principal) {
        if (principal == null) {
            return new Anonymous();
        }
        if (AuthUtil.isSystem(principal)) {
            return new SystemUser();
        }
        try {
            final String username = AuthUtil.getUsername(principal);
            return username == null ? new Anonymous() : new User(username);
        } catch (IllegalArgumentException e) {
            return new Anonymous();
        }
    }

    record Anonymous() implements Caller {
    }

    record User(String username) implements Caller {
    }

    /**
     * An internal service account of DBRepo itself, which may read every datasource.
     */
    record SystemUser() implements Caller {
    }
}
