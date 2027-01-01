# Upgrade database publication

## Existing installations

1. Stop writers and replication workers on all sites. Back up metadata including system-versioned
   history, query stores and pending replication jobs. Record the current public origin and resolver routes.
2. Run `dbrepo-metadata-db/migration/database-publication.sql` using the release's MariaDB client.
   Save the final result set with the upgrade log. The script keeps history and can be run again.
   Fresh installations already have the columns. Apply the same migration to Helm and live installations.
3. Review the report before granting any destructive editing rights. A current or former published database
   identifier gives `LEGACY_PUBLISHED`. Other pre-upgrade records remain `LEGACY_REVIEW`. The report shows
   earlier public access, citations and current replica links. Check archives and outboxes as well.
   Neither state grants draft privileges. Unknown dates and URLs stay empty. A private database may have
   been cited for years. Do not use its visibility, creation date or DOI deposit date as proof.
4. Configure the public HTTPS origin in `dbrepo.baseUrl` on each site. Keep the website URL pointed at the UI.
   Upgrade the services, clients and search mappings together. Refresh the index using the site's normal procedure.
   Restart workers after all peers understand publication notifications.
5. On a dedicated test instance create a private draft, publish the metadata twice and compare the two URLs
   and timestamps. Check anonymous access to the metadata and denial of access to the database. Add a replica
   and compare the record again before resuming normal operation.

## Clients and links

Creation always produces a private draft. Pre-1.16 clients sending public flags must publish explicitly,
then update visibility. Requests containing replica destinations return HTTP 409 before provisioning.
Use the add-replica operation after publication. Owners can still grant collaborators access during preparation.

The original site operator maintains `/pid/{record UUID}` and the HTML destination `/record/{record UUID}`.
Retain both routes and the old HTTPS hostname, certificate and redirects after a site move. Preserve
content negotiation, including JSON and JSON-LD. Restore the record and identifier tables together.
Changing data access, a database name or DOI settings must not change the stored URL. A replica retains the
original URL, even though its local database ID differs.

A database record describes changing data. A fixed citation points to a saved query at its historical
selection time. Retain the query store, view definitions, version mappings and table history. A CSV export
cannot replace them. The v2 result check covers row content and count. It cannot certify row order.
For position-sensitive analyses, store an explicit total order including a unique tie breaker and retain
the split membership. See the [RDA recommendations for dynamic data citation](https://www.rd-alliance.org/wp-content/uploads/2025/04/20250404_Dynamic_data_citation.pdf).
