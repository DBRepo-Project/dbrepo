# Permanently remove data from an archived table

Archiving a table hides it from active listings and preserves historical queries. A system user can archive even a directly cited table with `DELETE /api/v1/database/{db}/table/{table}`. Permanent removal is a separate, reasoned request. Only the `system` authority can submit it or read its audit record.

## Request and status

Use the following routes under `/api/v1/database/{db}/table/{table}`.

| Method and path | Result |
| --- | --- |
| `GET /purge/preflight` | Read the inventory of affected identifiers, stored queries and blockers. |
| `POST /purge` | Submit a JSON body such as `{"reason":"Depositor withdrawal, case 42"}`. An accepted request returns HTTP 202 and a status URL in `Location`. |
| `GET /purge` | Read the operation ID, requester, reason, timestamps, state and most recent error. |

The worker repeats the preflight before authorizing erasure. `QUEUED` means the request awaits inspection. `AUTHORIZED` means the worker has recorded the affected identifiers and queries and is waiting for storage confirmation. `BLOCKED` means the request requires attention. Inspect the preflight and submit the same reason again after resolving the blocker. Repeated submissions reuse the original operation and attribution. `COMPLETED` means the Data Service confirmed removal and Metadata committed the citation updates.

## Supported data and dependencies

The Data Service removes the local system-versioned InnoDB table, including its historical row versions. It records the operation and reserves the table identity and physical name. DBRepo can identify affected subsets when their stored native execution contexts prove which tables they used across all recorded query versions. An affected published PID continues to resolve to its citation and the time the data became unavailable. Its data download returns HTTP 410. The reason is visible to system users in the job record.

Preflight blocks unverified dependencies, including ambiguous historical queries, views, database-wide citations and incoming foreign keys. It also checks direct SQL writer grants and retained data in replication journals, snapshots and work tables. Configured peers, replicas and Galera clusters require a distributed purge protocol. This implementation blocks erasure in those deployments. Creating a new replica of a database containing a completed purge is also blocked while peers cannot preserve the purge record.

## Deployment and recovery

For existing installations, apply `dbrepo-metadata-db/migration/replication/schema.sql` before deploying the matching Metadata, Data and Replication services and UI. Preserve the metadata job tables and the Data Service's `dbrepo_purge_internal` schema during recovery. The worker retries uncertain storage responses with the original operation ID. A physical table replacement with the same name requires operator investigation.

The completion record covers the managed table and its MariaDB row history. Backups, database logs, exports and uploaded source files have their own retention policies. Reconcile purge records before making restored data accessible.

RDA WGDC recommendation R11 addresses the PID landing page. R13 and R14 address technology migration and verification. A permanent withdrawal records loss of access. A migration requires reproducing the cited result on its new infrastructure. [RDA Data Citation Recommendations](https://doi.org/10.15497/RDA00016)
