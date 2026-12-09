package at.ac.tuwien.ifs.dbrepo.tuple;

import at.ac.tuwien.ifs.dbrepo.core.exception.NotAllowedException;
import at.ac.tuwien.ifs.dbrepo.core.storage.UploadMetadata;

import java.security.Principal;
import java.util.UUID;

/**
 * The user who must own every Upload that a tuple names in a BLOB column. Resolved only when such a value is
 * present, so writes without BLOB values never need an upload identity.
 */
public sealed interface UploadOwner {

    /** The owner id as stored in the Upload's metadata. */
    String id() throws NotAllowedException;

    /** The authenticated caller of an API write. */
    static UploadOwner caller(Principal principal) {
        return new Caller(principal);
    }

    /** The Publisher of a broker message, by the subject id of their account. */
    static UploadOwner publisher(String subjectId) {
        return new Publisher(subjectId);
    }

    /** A trusted internal caller that may read any object in storage. */
    static UploadOwner system() {
        return SystemOwner.INSTANCE;
    }

    record Caller(Principal principal) implements UploadOwner {
        @Override
        public String id() throws NotAllowedException {
            return UploadMetadata.ownerId(principal);
        }
    }

    record Publisher(String subjectId) implements UploadOwner {
        @Override
        public String id() throws NotAllowedException {
            if (subjectId != null) {
                try {
                    if (UUID.fromString(subjectId).toString().equals(subjectId)) {
                        return subjectId;
                    }
                } catch (IllegalArgumentException ignored) {
                    /* only a validated canonical UUID identifies a publisher's uploads */
                }
            }
            throw new NotAllowedException("Upload ownership requires a valid subject");
        }
    }

    enum SystemOwner implements UploadOwner {
        INSTANCE;

        @Override
        public String id() {
            return UploadMetadata.SYSTEM_OWNER;
        }
    }

}
