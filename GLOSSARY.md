# DBRepo

DBRepo is a repository for research data in relational databases: users store, version, share and cite tables, views and subsets of their databases.

## Datasources and visibility

**Datasource**:
A database, table, view or subset: anything whose data a user can read.
_Avoid_: resource, data object

**Transparency**:
The visibility setting of a datasource that decides whether its data can be read by everyone, or only by users with Access.
_Avoid_: public flag, is_public

**Insights**:
The visibility setting of a datasource that decides whether its schema details (columns, the list of tables, view and subset queries) are shown to everyone, or only to users with Access.
_Avoid_: schema public, is_schema_public

**Subset**:
A stored query over the tables and views of one database, which can be run again at a point in time to return the same data.
_Avoid_: query, saved query

**Query Store**:
The per-database record of every subset that was created.
_Avoid_: query history, query log

**Readable**:
A datasource is readable by a caller when its Transparency is visible, the caller holds Access to its database, or the caller is a System user.
_Avoid_: read access, accessible

## Users and permissions

**Access**:
A user's grant on a database, at one of three levels: `read`, `write_own` or `write_all`. Every level allows reading.
_Avoid_: permission, grant (for this concept)

**System user**:
An internal service account of DBRepo itself, which may read every datasource.
_Avoid_: internal user, service user
