---
author: Martin Weise
---

This guide assumes you have already performed the
quick [Install on Docker](/infrastructures/dbrepo/1.13/maintainer-guide/install-docker/). You can (re-)configure most
components by executing:

```shell
make gen-secrets
```

Note that this script overwrites (previously generated) secrets, use with caution.

### Replication Peers

Cross-site replication sends shared credentials only to explicitly configured peers. Set
`REPLICATION_ALLOWED_SITES` in `.env` to a comma-separated list of trusted HTTPS origins, for example:

```dotenv
REPLICATION_ALLOWED_SITES=https://site-b.example.org,https://site-c.example.org
```

Configure this on every participating site before upgrading the metadata and replication services.
For Helm, use the list `replicationservice.allowedSites`. Empty configuration disables outbound
cross-site replication, including retries; local databases are unaffected. Existing queued work is
not removed. Sites must use root origins without paths, queries or embedded credentials. Redirects
are rejected; configure the final HTTPS origin directly. HTTP is permitted only for explicitly
listed loopback addresses during local development.

Use a dedicated shared replication account, never the system account, and a non-default password.
Only add sites whose administrators are trusted with those credentials. This allowlist does not
provide isolation between peers sharing the same account.

To make every new incoming database replica private at creation, set
`REPLICATION_PRIVATE_REPLICAS=true` on the receiving metadata service
(Helm: `replicationservice.privateReplicas: true`). The default is false.
After upgrading an existing site, apply the cumulative metadata migration in
`dbrepo-metadata-db/migration/replication/schema.sql` before starting the new metadata service.

For an existing replica, open **Settings → Replica visibility → Make this replica private**
on the receiving site as its local owner or a system administrator. This restricts the
database, table and view data and schemas, including future replicated objects, and disables
the managed dashboard. Existing local access grants continue to apply. The restriction
persists if the site default changes. To protect the first copy, enable the site default
before starting replication.

After changing the Docker configuration, recreate only the affected services, preserving volumes:

```shell
docker compose up -d --no-deps dbrepo-metadata-service dbrepo-replication-service
```

### Storage Service

You need to manually update the `s3_config.json` file when changing either `S3_ACCESS_KEY_ID` or `S3_SECRET_ACCESS_KEY`.

### Identity Service

Add the admin password to the `.env` file:

```shell
echo "IDENTITY_SERVICE_ADMIN_PASSWORD=$(openssl rand -hex 16) >> .env"
```

### Auth Service

We need to configure three components:

1. Environment
2. Client `dbrepo-client`
3. User federation `Identity Service`

First, add the admin password to the `.env` file:

```shell
echo "AUTH_SERVICE_ADMIN_PASSWORD=$(openssl rand -hex 16) >> .env"
```

First, access the Admin UI at [http://localhost:8080](http://localhost:8080) and change the client secret of the 
default `dbrepo-client` client:

<figure markdown>
![Change the Client Secret](/infrastructures/dbrepo/1.13/images/screenshots/auth-service-client-secret.png)
</figure>

Next, log into the Auth Service with the default credentials `admin` and the value of `AUTH_SERVICE_ADMIN_PASSWORD` 
and select the "dbrepo" realm :material-numeric-1-circle-outline:. In the sidebar, select the 
"User federation" :material-numeric-2-circle-outline: and from the provider list, select the "Identity Service" provider
:material-numeric-3-circle-outline:.

<figure markdown>
![Keycloak identitiy provider list](/infrastructures/dbrepo/1.13/images/screenshots/auth-service-ldap-1.png){ .img-border }
</figure>

Second, modify the Bind DN :material-numeric-1-circle-outline:. Change the **Bind credentials** to the desired 
password :material-numeric-2-circle-outline: from the variable `IDENTITY_SERVICE_ADMIN_PASSWORD` in `.env`.

<figure markdown>
![Keycloak identity provider settings](/infrastructures/dbrepo/1.13/images/screenshots/auth-service-ldap-2.png){ .img-border }
</figure>

### Apply

You need to remove all containers and volumes to apply the changes and then restart:

```shell
docker container stop $(docker container ls -aq -f "name=dbrepo-*")
docker container rm $(docker container ls -aq -f "name=dbrepo-*")
docker volume rm $(docker volume ls -q -f "name=dbrepo_*")
docker compose up -d
```

## Next Steps

You should now be able to view the front end at [http://localhost](http://localhost).

Please be warned that the default configuration is not intended for public deployments. It is only intended to have a
running system within minutes to play around within the system and explore features. It is strongly advised to change 
the default `.env` environment variables.

Next, create a [user account](/infrastructures/dbrepo/1.13/api/#create-user-account) and 
then [create a database](/infrastructures/dbrepo/1.13/api/#create-database) 
to [import a dataset](/infrastructures/dbrepo/1.13/api/#import-dataset).
