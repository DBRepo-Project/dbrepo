-- Stop writers and back up the versioned tables before running this upgrade.
SET @old_history = @@SESSION.system_versioning_alter_history;
SET SESSION system_versioning_alter_history = KEEP;
ALTER TABLE mdb_databases
    ADD COLUMN IF NOT EXISTS publication_state VARCHAR(32) NOT NULL DEFAULT 'LEGACY_REVIEW',
    ADD COLUMN IF NOT EXISTS first_published_at TIMESTAMP(6) NULL,
    ADD COLUMN IF NOT EXISTS record_url VARCHAR(512) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD UNIQUE INDEX IF NOT EXISTS uq_database_record_url (record_url);
ALTER TABLE mdb_identifiers MODIFY COLUMN execution TIMESTAMP(6) NULL;
SET SESSION system_versioning_alter_history = @old_history;

-- Historical evidence includes superseded identifiers. Do not invent a first
-- publication date from identifier creation or infer draft rights from access.
UPDATE mdb_databases d
SET d.publication_state = 'LEGACY_PUBLISHED'
WHERE d.publication_state = 'LEGACY_REVIEW'
  AND EXISTS (SELECT 1 FROM mdb_identifiers FOR SYSTEM_TIME ALL AS i
              WHERE i.dbid = d.id AND i.status = 'PUBLISHED' AND i.identifier_type = 'DATABASE');

-- Retain this report for operator review. These signals alone do not prove publication.
SELECT d.id, d.creation_location,
       EXISTS (SELECT 1 FROM mdb_databases FOR SYSTEM_TIME ALL AS h
               WHERE h.id = d.id AND (h.is_public OR h.is_schema_public)) AS ever_visible,
       EXISTS (SELECT 1 FROM mdb_identifiers FOR SYSTEM_TIME ALL AS i
               WHERE i.dbid = d.id AND i.status = 'PUBLISHED') AS has_published_citation,
       EXISTS (SELECT 1 FROM mdb_databases_replica_urls AS r
               WHERE r.database_id = d.id) AS has_replica
FROM mdb_databases AS d
WHERE d.publication_state = 'LEGACY_REVIEW'
ORDER BY d.id;
