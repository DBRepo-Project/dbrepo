package at.ac.tuwien.ifs.dbrepo.core.entity.database;

/** Only an explicit DRAFT permits pre-publication operations. Legacy records never acquire draft rights. */
public enum PublicationState {
    DRAFT, PUBLISHED, LEGACY_PUBLISHED, LEGACY_REVIEW
}
