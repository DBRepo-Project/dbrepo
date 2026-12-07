package at.ac.tuwien.ifs.dbrepo.service.outbox;

public enum TupleReplicationOutboxStatus {
    PENDING,
    PROCESSING,
    SUCCEEDED,
    FENCED,
    FAILED
}
