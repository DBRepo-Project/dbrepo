SET SESSION system_versioning_alter_history = KEEP;

ALTER TABLE mdb_databases
    ADD COLUMN IF NOT EXISTS replica_private BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS creation_location VARCHAR(255),
    ADD COLUMN IF NOT EXISTS origin_owner_site VARCHAR(255),
    ADD COLUMN IF NOT EXISTS origin_owner_issuer VARCHAR(255),
    ADD COLUMN IF NOT EXISTS origin_owner_subject VARCHAR(255),
    ADD COLUMN IF NOT EXISTS origin_owner_username VARCHAR(255),
    ADD COLUMN IF NOT EXISTS replication_access_status VARCHAR(32),
    ADD COLUMN IF NOT EXISTS replication_local_username VARCHAR(255);
ALTER TABLE mdb_tables ADD COLUMN IF NOT EXISTS creation_location VARCHAR(255),
    ADD COLUMN IF NOT EXISTS archived_at TIMESTAMP(6) NULL DEFAULT NULL;
ALTER TABLE mdb_view ADD COLUMN IF NOT EXISTS creation_location VARCHAR(255),
    ADD COLUMN IF NOT EXISTS archived_at TIMESTAMP(6) NULL DEFAULT NULL;

CREATE TABLE IF NOT EXISTS `mdb_replication_identity_mappings`
(
    id             VARCHAR(36)  NOT NULL DEFAULT UUID(),
    origin_site    VARCHAR(255) NOT NULL,
    origin_issuer  VARCHAR(255) NOT NULL,
    origin_subject VARCHAR(255) NOT NULL,
    local_username VARCHAR(255) NOT NULL,
    created        TIMESTAMP    NOT NULL DEFAULT NOW(),
    PRIMARY KEY (`id`),
    CONSTRAINT `uq_replication_identity_mapping` UNIQUE (`origin_site`, `origin_issuer`, `origin_subject`)
);

CREATE TABLE IF NOT EXISTS `mdb_databases_replica_urls`
(
    `database_id`         CHAR(36) NOT NULL,
    `replica_url`         TEXT     NOT NULL,
    `replica_database_id` CHAR(36) DEFAULT NULL,
    PRIMARY KEY (`database_id`, `replica_url`(255)),
    CONSTRAINT `fk_mdb_databases_replica_urls_database`
        FOREIGN KEY (`database_id`)
        REFERENCES `mdb_databases` (`id`)
        ON DELETE CASCADE
) WITH SYSTEM VERSIONING;

CREATE TABLE IF NOT EXISTS `mdb_tables_replica_urls`
(
    `table_id`         VARCHAR(36) NOT NULL,
    `replica_table_id` VARCHAR(36) DEFAULT NULL,
    `replica_url`      TEXT        NOT NULL,
    PRIMARY KEY (`table_id`, `replica_url`(255)),
    CONSTRAINT `fk_mdb_tables_replica_urls_table`
        FOREIGN KEY (`table_id`)
        REFERENCES `mdb_tables` (`id`)
        ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS `mdb_replication_notification_outbox`
(
    id                VARCHAR(36) NOT NULL DEFAULT UUID(),
    notification_type VARCHAR(64) NOT NULL,
    http_method       VARCHAR(16) NOT NULL,
    path              VARCHAR(255) NOT NULL,
    aggregate_id      VARCHAR(36),
    payload           LONGTEXT    NOT NULL,
    status            VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    attempts          INT         NOT NULL DEFAULT 0,
    last_error        TEXT,
    created           TIMESTAMP   NOT NULL DEFAULT NOW(),
    last_modified     TIMESTAMP,
    next_attempt_at   TIMESTAMP   NULL DEFAULT NOW(),
    PRIMARY KEY (`id`),
    INDEX idx_mdb_replication_notification_outbox_due (`status`, `next_attempt_at`),
    INDEX idx_mdb_replication_notification_outbox_aggregate (`aggregate_id`)
);

ALTER TABLE mdb_replication_notification_outbox
    MODIFY next_attempt_at TIMESTAMP NULL DEFAULT NOW();

-- Apply before deploying resumable replicated database/table creation.
-- Intents deliberately outlive failed metadata transactions and must not be pruned on retry.
CREATE TABLE IF NOT EXISTS mdb_replication_creations (
    id VARCHAR(36) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    parent_id VARCHAR(36) NOT NULL,
    physical_name VARCHAR(64) NOT NULL,
    payload_hash VARCHAR(64) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_replication_creation_name (kind, parent_id, physical_name)
) ENGINE=InnoDB;

-- Apply before deploying the metadata service. Safe to run again.
SET SESSION system_versioning_alter_history = KEEP;
ALTER TABLE mdb_have_access ADD COLUMN IF NOT EXISTS sql_grant_pending BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE mdb_identifiers ADD COLUMN IF NOT EXISTS data_unavailable_at TIMESTAMP(6) NULL;

CREATE TABLE IF NOT EXISTS mdb_table_purge_jobs (
    table_id        VARCHAR(36)   NOT NULL,
    database_id     VARCHAR(36)   NOT NULL,
    operation_id    VARCHAR(36)   NOT NULL,
    physical_id     BIGINT,
    requested_by    VARCHAR(255)  NOT NULL,
    reason          VARCHAR(2048) NOT NULL,
    requested_at    TIMESTAMP(6)  NOT NULL,
    completed_at    TIMESTAMP(6)  NULL,
    next_attempt_at TIMESTAMP(6)  NULL,
    last_error      VARCHAR(255),
    attempts        INT           NOT NULL DEFAULT 0,
    status          VARCHAR(32)   NOT NULL,
    PRIMARY KEY (table_id),
    UNIQUE KEY uq_table_purge_operation (operation_id),
    INDEX idx_table_purge_due (next_attempt_at),
    INDEX idx_table_purge_database (database_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS mdb_table_purge_subsets (
    table_id VARCHAR(36) NOT NULL,
    subset_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (table_id, subset_id),
    FOREIGN KEY (table_id) REFERENCES mdb_table_purge_jobs (table_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS mdb_table_purge_identifiers (
    table_id VARCHAR(36) NOT NULL,
    identifier_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (table_id, identifier_id),
    FOREIGN KEY (table_id) REFERENCES mdb_table_purge_jobs (table_id)
) ENGINE=InnoDB;

ALTER TABLE mdb_table_purge_jobs
    ADD COLUMN IF NOT EXISTS coordinator_site VARCHAR(512),
    ADD COLUMN IF NOT EXISTS physical_name VARCHAR(64),
    ADD COLUMN IF NOT EXISTS origin_database_id VARCHAR(36),
    ADD COLUMN IF NOT EXISTS origin_table_id VARCHAR(36);

CREATE TABLE IF NOT EXISTS mdb_table_purge_sites (
    table_id         VARCHAR(36) NOT NULL,
    position_no      INT NOT NULL,
    site_url         VARCHAR(512) NOT NULL,
    site_database_id VARCHAR(36) NOT NULL,
    site_table_id    VARCHAR(36) NOT NULL,
    phase            VARCHAR(32) NOT NULL,
    acknowledged_at  TIMESTAMP(6) NULL,
    detail           VARCHAR(255),
    PRIMARY KEY (table_id, position_no),
    UNIQUE KEY uq_table_purge_site (table_id, site_url),
    FOREIGN KEY (table_id) REFERENCES mdb_table_purge_jobs (table_id)
) ENGINE=InnoDB;
