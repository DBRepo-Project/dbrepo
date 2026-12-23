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

## Replicated databases

Submit the same request on the primary after archiving the table. The status includes the operation ID and a `sites` list with each site's database ID, table ID, phase, last acknowledgement time and outstanding error. Site-specific IDs can differ. The system-only `GET /purge/preflight?coordinated=true` inspects the roster saved with the request.

| Job state | What happens |
| --- | --- |
| `INVENTORY` | Each site checks its physical table, query and citation dependencies, retained deliveries and replica mappings. |
| `FENCING` | The site reserves the table and stops delivery of its changes. Its records and row history still exist. |
| `PREPARED` | The site has checked its inventory under the fence. The primary waits for every site to confirm this phase. |
| `COMMITTING` | The primary has recorded the decision to erase. Each site verifies that decision, removes its copies and records when its affected citations became unavailable. |
| `COMPLETED` | On the primary, every participating site has acknowledged removal. |

An offline site stays in the roster. The worker retries with the original operation ID. Use the site details and coordinated preflight report to investigate a stalled request. Incomplete mappings discovered when the request is first submitted produce `BLOCKED`. Finish the registration and resubmit the same reason. After fencing has started, keep the operation and its receipts in place throughout recovery.

The replication journal keeps sequence numbers for purged events and removes the tuple payloads. A new replica must install the table's withdrawal record before importing history or replaying writes. The table identity and physical name stay reserved. Other tables and independently reproducible subsets continue to replicate.

## Supported data and dependencies

The Data Service removes the local system-versioned InnoDB table, including its historical row versions. It records the operation and reserves the table identity and physical name. DBRepo can identify affected subsets when their stored native execution contexts prove which tables they used across all recorded query versions. An affected published PID continues to resolve to its citation and the time the data became unavailable. Its data download returns HTTP 410. The reason is visible to system users in the job record.

Preflight blocks unverified dependencies, including ambiguous historical queries, views, database-wide citations and incoming foreign keys. It also checks direct SQL writer grants and retained data in replication journals, snapshots and work tables. Coordinated erasure supports mapped REST replicas with verifiable storage and delivery inventories. Galera data clusters and databases with RabbitMQ delivery history block preparation because the services cannot certify erasure across those stores. Legacy transport records with unknown queue history also block preparation. The coordinated preflight reports the reason. A site with an older service that cannot attest to its inventory also blocks the operation.

New replicas give the dedicated replication account read-only SQL access. Replication writes use the Data Service. During preparation, `DATA_managed_replica_sql_grant` identifies the stock write grant that older versions gave this account. After verifying the replica's database creation record and the exact privileges, the Data Service removes that grant's write privileges for this schema and closes the account's sessions on it. Other direct writers and custom grants require operator review.

## Deployment and recovery

For existing installations, apply `dbrepo-metadata-db/migration/replication/schema.sql` before deploying the matching Metadata, Data and Replication services and UI. Upgrade every participant. After the first replication fence is saved, the outbox uses format version 2. Older Replication Service versions cannot read that file. Preserve the metadata job and site tables, the Data Service's `dbrepo_purge_internal` schema, and the Replication Service's persistent outbox and routes together during recovery. The worker retries uncertain storage responses with the original operation ID. A physical table replacement with the same name requires operator investigation.

A partially created legacy replica can resume with its original database UUID when the primary confirms an empty purge manifest. Older releases derived that UUID without the destination site. If completed purges exist, verify the destination's creation reservation and reconcile its database UUID with the registered site mapping on the primary before retrying. Bootstrap returns HTTP 409 until it can bind the withdrawal records to that site.

The completion record covers the managed table and its MariaDB row history. Backups, database logs, exports and uploaded source files have their own retention policies. Reconcile purge records before making restored data accessible.

RDA WGDC recommendation R11 addresses the PID landing page. R13 and R14 address technology migration and verification. A permanent withdrawal records loss of access. A migration requires reproducing the cited result on its new infrastructure. [RDA Data Citation Recommendations](https://doi.org/10.15497/RDA00016)

## Acceptance test

Run `.scripts/replicated-purge-acceptance.py --help` for the three-site fixture requirements. The test pauses one replica with an update queued, retries the same request, and adds a fresh replica after completion. It checks physical table history, delayed replay, published PID resolution, HTTP 410 for affected data, and the original result hash through an unrelated published citation. Use three disposable Compose projects with REST replication and standalone MariaDB.
