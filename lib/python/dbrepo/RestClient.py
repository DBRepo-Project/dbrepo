import logging
import os
import sys
from io import BytesIO
from uuid import uuid4
from typing import Literal
from urllib.parse import quote

import requests
from pandas import DataFrame
from pydantic import TypeAdapter

from dbrepo.api.dto import *
from dbrepo.api.exceptions import ResponseCodeError, NotExistsError, \
    ForbiddenError, MalformedError, NameExistsError, QueryStoreError, ExternalSystemError, \
    AuthenticationError, FormatNotAvailable, RequestError, ServiceError, ServiceConnectionError
from dbrepo.api.mapper import query_to_subset, dataframe_to_table_definition

logging.basicConfig(format='%(asctime)s %(name)-12s %(levelname)-6s %(message)s', level=logging.INFO,
                    stream=sys.stdout)


class RestClient:
    """
    The RestClient class for communicating with the DBRepo REST API. All parameters can be set also via environment \
    variables, e.g. set endpoint with REST_API_ENDPOINT, username with REST_API_USERNAME, etc. You can override \
    the constructor parameters with the environment variables.

    :param endpoint: The REST API endpoint. Optional. Default: `http://gateway-service`
    :param username: The REST API username. Optional.
    :param password: The REST API password. Optional.
    :param secure: When set to false, the requests library will not verify the authenticity of your TLS/SSL
        certificates (i.e. when using self-signed certificates). Default: `True`.
    """
    endpoint: str = None
    username: str = None
    password: str = None
    secure: bool = None

    def __init__(self,
                 endpoint: str = 'http://localhost',
                 username: str = None,
                 password: str = None,
                 secure: bool = True) -> None:
        self.endpoint = os.environ.get('REST_API_ENDPOINT', endpoint)
        self.username = os.environ.get('REST_API_USERNAME', username)
        self.password = os.environ.get('REST_API_PASSWORD', password)
        if os.environ.get('REST_API_SECURE') is not None:
            self.secure = os.environ.get('REST_API_SECURE') == 'True'
        else:
            self.secure = secure
        logging.debug(
            f'initialized rest client with endpoint={self.endpoint}, username={username}, verify_ssl={secure}')

    def _wrapper(self, method: str, url: str, params: [(str,)] = None, payload=None, headers: dict = None,
                 force_auth: bool = False, files: dict = None) -> requests.Response:
        if force_auth and (self.username is None and self.password is None):
            raise AuthenticationError(f"Failed to perform request: authentication required")
        url = f'{self.endpoint}{url}'
        logging.debug(f'method: {method}')
        logging.debug(f'url: {url}')
        if params is not None:
            logging.debug(f'params: {params}')
        logging.debug(f'secure: {self.secure}')
        if headers is not None:
            logging.debug(f'headers: {headers}')
        else:
            headers = dict()
            logging.debug(f'no headers set')
        if payload is not None:
            payload = payload.model_dump(by_alias=True)
        auth = None
        if self.username is None and self.password is not None:
            headers["Authorization"] = f"Bearer {self.password}"
            logging.debug(f'configured for oidc/bearer auth')
        elif self.username is not None and self.password is not None:
            auth = (self.username, self.password)
            logging.debug(f'configured for basic auth: username={self.username}, password=(hidden)')
        return requests.request(method=method, url=url, auth=auth, verify=self.secure,
                                json=payload, headers=headers, params=params, files=files)

    def whoami(self) -> str | None:
        """
        Print the username.

        :returns: The username, if set.
        """
        if self.username is not None:
            print(f"{self.username}")
            return self.username
        print(f"No username set!")
        return None

    def get_users(self) -> List[UserBrief]:
        """
        Get all users.

        :returns: List of users, if successful.

        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/user'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[UserBrief]).validate_python(body)
        raise ResponseCodeError(f'Failed to find users: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_units(self) -> List[UnitBrief]:
        """Removed server API. Use column concept_uri/unit_uri metadata instead.

        :raises NotImplementedError: The unit registry API was removed from the server.
        """
        raise NotImplementedError(
            "get_units is unavailable: the server's unit registry API was removed. "
            "Read concept_uri/unit_uri from get_table() columns or set them with update_table_column()."
        )

    def get_user(self, username: str) -> User:
        """
        Get a user with the given username.

        :returns: The user, if successful.

        :raises ResponseCodeError: If something went wrong with the retrieval.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the user does not exist.
        """
        url = f'/api/v1/user/{username}'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return User.model_validate(body)
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to find user: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to find user: not found')
        raise ResponseCodeError(f'Failed to find user: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def update_user(self, username: str, theme: str, language: str, firstname: str = None, lastname: str = None,
                    affiliation: str = None, orcid: str = None) -> UserBrief:
        """
        Updates a user with the given username.

        :param username: The username of the user that should be updated.
        :param theme: The user theme. One of "light", "dark", "light-contrast", "dark-contrast".
        :param language: The user language localization. One of "en", "de".
        :param firstname: The updated given name. Optional.
        :param lastname: The updated family name. Optional.
        :param affiliation: The updated affiliation identifier. Optional.
        :param orcid: The updated ORCID identifier. Optional.

        :returns: The user, if successful.

        :raises MalformedError: If the payload was rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the user does not exist.
        :raises ResponseCodeError: If something went wrong with the update.
        """
        url = f'/api/v1/user/{username}'
        response = self._wrapper(method="put", url=url, force_auth=True,
                                 payload=UpdateUser(theme=theme, language=language, firstname=firstname,
                                                    lastname=lastname, affiliation=affiliation, orcid=orcid))
        if response.status_code == 202:
            body = response.json()
            return UserBrief.model_validate(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to update user: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to update user password: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to update user: user not found')
        raise ResponseCodeError(f'Failed to update user: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def get_containers(self) -> List[ContainerBrief]:
        """
        Get all containers.

        :returns: List of containers, if successful.

        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/container'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[ContainerBrief]).validate_python(body)
        raise ResponseCodeError(f'Failed to find containers: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_container(self, container_id: str) -> Container:
        """
        Get a container with the given id.

        :returns: List of containers, if successful.

        :raises NotExistsError: If the container does not exist.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/container/{container_id}'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return Container.model_validate(body)
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get container: not found')
        raise ResponseCodeError(f'Failed to get container: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_databases(self) -> List[DatabaseBrief]:
        """
        Get all databases.

        :returns: List of databases, if successful.

        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[DatabaseBrief]).validate_python(body)
        raise ResponseCodeError(f'Failed to find databases: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_databases_count(self) -> int:
        """
        Count all databases.

        :returns: Count of databases if successful.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database'
        response = self._wrapper(method="head", url=url)
        if response.status_code == 200:
            return int(response.headers.get("x-count"))
        raise ResponseCodeError(f'Failed to find databases: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_database(self, database_id: str) -> Database:
        """
        Get a databases with the given id.

        :param database_id: The database id.

        :returns: The database, if successful.

        :raises NotExistsError: If the container does not exist.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return Database.model_validate(body)
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to find database: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to find database: not found')
        raise ResponseCodeError(f'Failed to find database: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def create_database(self, name: str, container_id: str, is_public: bool = False,
                        is_schema_public: bool = False, replica_urls: List[str] = None) -> Database:
        """
        Create a private draft. Publish explicitly with publish_database.

        :param name: The name of the database.
        :param container_id: The container id.
        :param is_public: Legacy argument, ignored by servers starting with 1.16.
        :param is_schema_public: Legacy argument, ignored by servers starting with 1.16.
        :param replica_urls: For legacy servers only. Add replicas after publication on 1.16.

        :returns: The database, if successful.

        :raises MalformedError: If the payload was rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the container does not exist.
        :raises QueryStoreError: If something went wrong with the query store.
        :raises ServiceConnectionError: If something went wrong with the connection to the search service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database'
        response = self._wrapper(method="post", url=url, force_auth=True,
                                 payload=CreateDatabase(name=name, container_id=container_id, is_public=is_public,
                                                        is_schema_public=is_schema_public,
                                                        replica_urls=replica_urls))
        if response.status_code == 201:
            body = response.json()
            return self.get_database(body['id'])
        if response.status_code == 400:
            raise MalformedError(f'Failed to create database: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to create database: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to create database: container not found')
        if response.status_code == 409:
            if replica_urls:
                raise MalformedError('Add replicas after publishing the database')
            raise QueryStoreError(f'Failed to create database: failed to create query store in data database')
        if response.status_code == 502:
            raise ServiceConnectionError(f'Failed to create database: failed to establish connection to search service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to create database: failed to create in search service')
        raise ResponseCodeError(f'Failed to create database: response code: {response.status_code} is not '
                                f'201 (CREATED): {response.text}')

    def publish_database(self, database_id: str, *, title: str, creator: str, publisher: str) -> DatabaseBrief:
        """
        Publish public metadata once, without changing access or requesting a DOI.
        Repeating this call returns the original record_url and first_published_at.
        """
        url = f'/api/v1/database/{database_id}/publish'
        metadata = PublishDatabase(title=title, creator=creator, publisher=publisher)
        response = self._wrapper(method="put", url=url, force_auth=True, payload=metadata)
        if response.status_code == 200:
            return DatabaseBrief.model_validate(response.json())
        if response.status_code in (400, 409):
            raise MalformedError(f'Cannot publish database: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError('Publication requires the database owner at the original site')
        if response.status_code == 404:
            raise NotExistsError('Database or publication endpoint not found')
        raise ResponseCodeError(f'Cannot publish database ({response.status_code}): {response.text}')

    def update_database_replication_url(self, database_id: str, replica_url: str,
                                        replica_database_id: str) -> DatabaseBrief:
        """
        Update a configured database replica URL with the remote database id.

        :param database_id: The local database id.
        :param replica_url: The configured replica site API URL.
        :param replica_database_id: The remote database id at the replica site.

        :returns: The updated database, if successful.

        :raises AuthenticationError: If authentication failed or is missing.
        :raises MalformedError: If the replica URL is not configured on the database.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database does not exist.
        :raises ServiceConnectionError: If something went wrong with the connection to the search service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the update.
        """
        url = f'/api/v1/database/{database_id}/replication-url'
        response = self._wrapper(method="put", url=url, force_auth=True,
                                 payload=UpdateDatabaseReplicationUrl(replica_url=replica_url,
                                                                      replica_database_id=replica_database_id))
        if response.status_code == 202:
            body = response.json()
            return DatabaseBrief.model_validate(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to update database replication URL: {response.text}')
        if response.status_code == 401:
            raise AuthenticationError(f'Failed to update database replication URL: authentication failed')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to update database replication URL: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to update database replication URL: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to update database replication URL: failed to establish connection to search service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to update database replication URL: failed to update in search service')
        raise ResponseCodeError(
            f'Failed to update database replication URL: response code: {response.status_code} is not '
            f'202 (ACCEPTED): {response.text}')

    def find_local_database_id_by_replica_database_id(self, replica_database_id: str) -> LocalDatabaseId:
        """
        Find the local database id for a known replica database id.

        :param replica_database_id: The replica database id.

        :returns: The local and replica database id pair, if successful.

        :raises AuthenticationError: If authentication failed or is missing.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the replica database id is unknown.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/replica/{replica_database_id}/local-id'
        response = self._wrapper(method="get", url=url, force_auth=True)
        if response.status_code == 200:
            body = response.json()
            return LocalDatabaseId.model_validate(body)
        if response.status_code == 401:
            raise AuthenticationError(f'Failed to find local database id: authentication failed')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to find local database id: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to find local database id: not found')
        raise ResponseCodeError(f'Failed to find local database id: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def create_container(self, name: str, host: str, image_id: str, privileged_username: str, privileged_password: str,
                         port: int = None, ui_host: str = None, ui_port: int = None, quota: int = 50,
                         readonly_username: str = None, readonly_password: str = None) -> Container:
        """
        Register a container instance executing a given container image. Note that this does not create a container,
        but only saves it in the metadata database to be used within DBRepo. The container still needs to be created
        through e.g. `docker run image:tag -d`.

        :param name: The container name.
        :param host: The container hostname.
        :param image_id: The container image id.
        :param privileged_username: The container privileged user username.
        :param privileged_password: The container privileged user password.
        :param port: The container port bound to the host. Optional.
        :param ui_host: The container hostname displayed in the user interface. Optional. Default: value of `host`.
        :param ui_port: The container port displayed in the user interface. Optional. Default: `default_port` of image.

        :param quota: Maximum number of databases on this container. Default: 50.
        :param readonly_username: Dedicated read-only database username. Required by the server.
        :param readonly_password: Plaintext password for that read-only user. Required by the server.

        :returns: The container, if successful.

        :raises MalformedError: If the payload was rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the container does not exist.
        :raises NameExistsError: If a container with this name already exists.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/container'
        response = self._wrapper(method="post", url=url, force_auth=True,
                                 payload=CreateContainer(name=name, host=host, image_id=image_id,
                                                         privileged_username=privileged_username,
                                                         privileged_password=privileged_password, port=port,
                                                         ui_host=ui_host, ui_port=ui_port, quota=quota,
                                                         readonly_username=readonly_username,
                                                         readonly_password=readonly_password))
        if response.status_code == 201:
            body = response.json()
            return Container.model_validate(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to create container: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to create container: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to create container: container not found')
        if response.status_code == 409:
            raise NameExistsError(f'Failed to create container: container name already exists')
        raise ResponseCodeError(f'Failed to create container: response code: {response.status_code} is not '
                                f'201 (CREATED): {response.text}')

    def update_database_visibility(self, database_id: str, is_public: bool, is_schema_public: bool,
                                   is_dashboard_enabled: bool) -> Database:
        """
        Updates the database visibility of a database with the given database id.

        :param database_id: The database id.
        :param is_public: The visibility of the data. If set to `True` the data will be publicly visible.
        :param is_schema_public: The visibility of the schema metadata. If set to `True` the schema metadata will be publicly visible.
        :param is_dashboard_enabled: If set to `True`, the provisioned dashboard for this database is enabled.

        :returns: The database, if successful.

        :raises MalformedError: If the payload was rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database does not exist.
        :raises ServiceConnectionError: If something went wrong with the connection to the search service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the update.
        """
        url = f'/api/v1/database/{database_id}/visibility'
        response = self._wrapper(method="put", url=url, force_auth=True,
                                 payload=ModifyVisibility(is_public=is_public, is_schema_public=is_schema_public,
                                                          is_dashboard_enabled=is_dashboard_enabled))
        if response.status_code == 202:
            return self.get_database(database_id)
        if response.status_code == 400:
            raise MalformedError(f'Failed to update database visibility: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to update database visibility: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to update database visibility: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to update database visibility: failed to establish connection to search service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to update database visibility: failed to update in search service')
        raise ResponseCodeError(
            f'Failed to update database visibility: response code: {response.status_code} is not 202 (ACCEPTED)')

    def update_database_owner(self, database_id: str, username: str) -> DatabaseBrief:
        """
        Updates the database owner of a database with the given database id.

        :param database_id: The database id.
        :param username: The username of the new owner.

        :returns: The brief database response, if successful.

        :raises MalformedError: If the payload was rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database does not exist.
        :raises ServiceConnectionError: If something went wrong with the connection to the search service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the update.
        """
        url = f'/api/v1/database/{database_id}/owner'
        response = self._wrapper(method="put", url=url, force_auth=True, payload=ModifyOwner(username=username))
        if response.status_code == 202:
            body = response.json()
            return DatabaseBrief.model_validate(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to update database owner: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to update database owner: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to update database owner: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to update database owner: failed to establish connection to search service')
        if response.status_code == 503:
            raise ServiceError(
                f'Failed to update database owner: failed to update in search service')
        raise ResponseCodeError(
            f'Failed to update database owner: response code: {response.status_code} is not 202 (ACCEPTED)')

    def update_database_schema(self, database_id: str) -> DatabaseBrief:
        """
        Updates the database table and view metadata of a database with the given database id.

        :param database_id: The database id.

        :returns: The updated database, if successful.

        :raises MalformedError: If the payload was rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database does not exist.
        :raises ServiceConnectionError: If something went wrong with the connection to the data service.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the update.
        """
        url = f'/api/v1/database/{database_id}/metadata/table'
        response = self._wrapper(method="put", url=url, force_auth=True)
        if response.status_code == 200:
            response.json()
            url = f'/api/v1/database/{database_id}/metadata/view'
            response = self._wrapper(method="put", url=url, force_auth=True)
            if response.status_code == 200:
                body = response.json()
                return DatabaseBrief.model_validate(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to update database schema: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to update database schema: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to update database schema: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to update database schema: failed to establish connection to search service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to update database schema: failed to update in search service')
        raise ResponseCodeError(
            f'Failed to update database schema: response code: {response.status_code} is not 200 (OK)')

    def _replication_request(self, method: str, url: str, *, expected=(200,), payload=None,
                             params=None) -> requests.Response:
        if self.password is None:
            raise AuthenticationError('Replication requires credentials or a bearer token')
        response = self._wrapper(method=method, url=url, force_auth=True, payload=payload, params=params)
        if response.status_code in expected:
            return response
        error = {
            400: MalformedError,
            401: AuthenticationError,
            403: ForbiddenError,
            404: NotExistsError,
            422: MalformedError,
            502: ServiceConnectionError,
            503: ServiceError,
        }.get(response.status_code, ResponseCodeError)
        raise error(f'{method.upper()} {url} returned {response.status_code}: {response.text}')

    def add_database_replica(self, database_id: str, replica_url: str) -> ReplicationQueued:
        """Queue a replica on the primary site as its owner or a system administrator."""
        url = f'/api/v1/database/{database_id}/replicas'
        response = self._replication_request('post', url, expected=(202,),
                                             payload=AddDatabaseReplica(replica_url=replica_url))
        return ReplicationQueued.model_validate(response.json())

    def restrict_database_replica(self, database_id: str) -> None:
        """Make a local replica and its current and future tables and views private."""
        url = f'/api/v1/database/{database_id}/replica/privacy'
        self._replication_request('put', url, expected=(204,))

    def get_replication_transports(self) -> ReplicationTransports:
        """List trusted sites, RabbitMQ peers and saved transport routes."""
        url = f'/api/replication/transports'
        return ReplicationTransports.model_validate(self._replication_request('get', url).json())

    def update_replication_transport(self, database_id: str, site: str,
                                     transport: Literal["REST", "RABBITMQ"]) -> None:
        """Select the transport for one database and peer. Requires system access."""
        url = f'/api/replication/transports/{database_id}'
        self._replication_request('put', url, payload=ReplicationTransportSelection(site=site, transport=transport))

    def get_replication_access(self) -> List[ReplicationAccess]:
        """List owner mappings for all target replicas, including pending mappings."""
        url = f'/api/v1/database/replication-access'
        return TypeAdapter(List[ReplicationAccess]).validate_python(self._replication_request('get', url).json())

    def get_pending_replication_access(self) -> List[ReplicationAccess]:
        """List replicas awaiting assignment to a local user."""
        url = f'/api/v1/database/replication-access/pending'
        return TypeAdapter(List[ReplicationAccess]).validate_python(self._replication_request('get', url).json())

    def map_replication_access(self, database_id: str, local_username: str) -> ReplicationAccess:
        """Map the origin owner of a target replica to a local user."""
        url = f'/api/v1/database/{database_id}/replication-access'
        response = self._replication_request('put', url, expected=(202,),
                                             payload=ReplicationAccessMapping(local_username=local_username))
        return ReplicationAccess.model_validate(response.json())

    def reconcile_replication_access(self, database_id: str) -> None:
        """Revoke legacy write privileges on the replica while preserving the owner mapping."""
        url = f'/api/v1/database/{database_id}/replication-access/reconcile'
        self._replication_request('post', url, expected=(204,))

    def get_replication_outbox(self) -> List[ReplicationOutboxEntry]:
        """List replication-service jobs, their dependencies and retry state."""
        url = f'/api/replication/outbox'
        response = self._replication_request('get', url)
        return TypeAdapter(List[ReplicationOutboxEntry]).validate_python(response.json())

    def retry_replication_outbox(self) -> int:
        """Retry due replication-service jobs and return their count."""
        url = f'/api/replication/outbox/retry'
        response = self._replication_request('post', url)
        return TypeAdapter(int).validate_python(response.json()['retried'], strict=True)

    def retry_replication_outbox_entry(self, entry_id: str) -> bool:
        """Retry one replication-service job and report whether it was retried."""
        url = f'/api/replication/outbox/{entry_id}/retry'
        response = self._replication_request('post', url)
        return TypeAdapter(bool).validate_python(response.json()['retried'], strict=True)

    def cancel_replication_outbox_entry(self, entry_id: str, reason: str) -> ReplicationOutboxEntry:
        """Stop future retries and record the reason. Already delivered changes remain in place."""
        url = f'/api/replication/outbox/{entry_id}/cancel'
        response = self._replication_request('post', url, payload=ReplicationCancellation(reason=reason))
        return ReplicationOutboxEntry.model_validate(response.json())

    def get_replication_journal(self, database_id: str, after: int = 0, through: int | None = None,
                                limit: int = 100) -> ReplicationJournal:
        """Read retained events. Reuse through and pass next_after as after for the next page."""
        url = f'/api/v1/database/{database_id}/replication/journal'
        params = [('after', after), ('limit', limit)]
        if through is not None:
            params.append(('through', through))
        response = self._replication_request('get', url, params=params)
        return ReplicationJournal.model_validate(response.json())

    def get_replication_status(self) -> ReplicationStatus:
        """
        Get replication dependency health and local outbox backlog.

        :returns: The replication status, if successful.

        :raises AuthenticationError: If authentication failed or is missing.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/replication/status'
        response = self._wrapper(method="get", url=url, force_auth=True)
        if response.status_code == 200:
            body = response.json()
            return ReplicationStatus.model_validate(body)
        if response.status_code == 401:
            raise AuthenticationError(f'Failed to get replication status: authentication failed')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to get replication status: not allowed')
        raise ResponseCodeError(f'Failed to get replication status: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def synchronise_database_replication(
            self, database_id: str, page_size: int = 100
    ) -> QueuedDatabaseSynchronisation | DatabaseSynchronisationResult:
        """
        Queue synchronisation for all replicated tables in a database.

        :param database_id: The database id.
        :param page_size: Maximum number of source tuples per page.
        :returns: The table count and queued job IDs, or completed counters on older sites.
        """
        url = f'/api/replication/data/synchronise/database/{database_id}'
        response = self._replication_request('post', url, expected=(202, 200), params=[('pageSize', page_size)])
        if response.status_code == 202:
            return QueuedDatabaseSynchronisation.model_validate(response.json())
        return DatabaseSynchronisationResult.model_validate(response.json())

    def synchronise_table_replication(
            self, database_id: str, table_id: str, page_size: int = 100
    ) -> QueuedDataSynchronisation | DataSynchronisationResult:
        """
        Queue synchronisation of one table to its configured replica sites.

        :param database_id: The database id.
        :param table_id: The table id.
        :param page_size: Maximum number of source tuples per page.
        :returns: Queued job IDs, or completed counters on older sites.
        """
        url = f'/api/replication/data/synchronise/database/{database_id}/table/{table_id}'
        response = self._replication_request('post', url, expected=(202, 200), params=[('pageSize', page_size)])
        if response.status_code == 202:
            return QueuedDataSynchronisation.model_validate(response.json())
        return DataSynchronisationResult.model_validate(response.json())

    def update_table_replication_url(self, database_id: str, table_id: str, replica_url: str,
                                     replica_table_id: str) -> TableBrief:
        """
        Update a configured table replica URL with the remote table id.

        :param database_id: The local database id.
        :param table_id: The local table id.
        :param replica_url: The configured replica site API URL.
        :param replica_table_id: The remote table id at the replica site.

        :returns: The updated table, if successful.

        :raises AuthenticationError: If authentication failed or is missing.
        :raises MalformedError: If the replica URL is not configured on the table.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database or table does not exist.
        :raises ServiceConnectionError: If something went wrong with the connection to the search service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the update.
        """
        url = f'/api/v1/database/{database_id}/table/{table_id}/replication-url'
        response = self._wrapper(method="put", url=url, force_auth=True,
                                 payload=UpdateTableReplicationUrl(replica_url=replica_url,
                                                                   replica_table_id=replica_table_id))
        if response.status_code == 202:
            body = response.json()
            return TableBrief.model_validate(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to update table replication URL: {response.text}')
        if response.status_code == 401:
            raise AuthenticationError(f'Failed to update table replication URL: authentication failed')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to update table replication URL: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to update table replication URL: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to update table replication URL: failed to establish connection to search service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to update table replication URL: failed to update in search service')
        raise ResponseCodeError(
            f'Failed to update table replication URL: response code: {response.status_code} is not '
            f'202 (ACCEPTED): {response.text}')

    def find_local_table_id_by_replica_table_id(self, database_id: str, replica_table_id: str) -> LocalTableId:
        """
        Find the local table id for a known replica table id.

        :param database_id: The local database id.
        :param replica_table_id: The replica table id.

        :returns: The local and replica table id pair, if successful.

        :raises AuthenticationError: If authentication failed or is missing.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the replica table id is unknown.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/table/replica/{replica_table_id}/local-id'
        response = self._wrapper(method="get", url=url, force_auth=True)
        if response.status_code == 200:
            body = response.json()
            return LocalTableId.model_validate(body)
        if response.status_code == 401:
            raise AuthenticationError(f'Failed to find local table id: authentication failed')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to find local table id: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to find local table id: not found')
        raise ResponseCodeError(f'Failed to find local table id: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_metadata_replication_outbox(self) -> List[MetadataReplicationOutboxEntry]:
        """
        List persisted metadata replication notifications and their retry state.

        :returns: List of metadata replication outbox entries, if successful.

        :raises AuthenticationError: If authentication failed or is missing.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/metadata/replication/outbox'
        response = self._wrapper(method="get", url=url, force_auth=True)
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[MetadataReplicationOutboxEntry]).validate_python(body)
        if response.status_code == 401:
            raise AuthenticationError(f'Failed to get metadata replication outbox: authentication failed')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to get metadata replication outbox: not allowed')
        raise ResponseCodeError(
            f'Failed to get metadata replication outbox: response code: {response.status_code} is not '
            f'200 (OK): {response.text}')

    def retry_metadata_replication_outbox(self) -> int:
        """
        Retry all due metadata replication notifications.

        :returns: Number of retried entries, if successful.

        :raises AuthenticationError: If authentication failed or is missing.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises ResponseCodeError: If something went wrong with the retry.
        """
        url = f'/api/metadata/replication/outbox/retry'
        response = self._wrapper(method="post", url=url, force_auth=True)
        if response.status_code == 200:
            return int(response.json().get('retried'))
        if response.status_code == 401:
            raise AuthenticationError(f'Failed to retry metadata replication outbox: authentication failed')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to retry metadata replication outbox: not allowed')
        raise ResponseCodeError(
            f'Failed to retry metadata replication outbox: response code: {response.status_code} is not '
            f'200 (OK): {response.text}')

    def retry_metadata_replication_outbox_entry(self, entry_id: str) -> bool:
        """
        Retry one metadata replication notification by id.

        :param entry_id: The metadata replication outbox entry id.

        :returns: Whether the entry was retried.

        :raises AuthenticationError: If authentication failed or is missing.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the outbox entry does not exist.
        :raises ResponseCodeError: If something went wrong with the retry.
        """
        url = f'/api/metadata/replication/outbox/{entry_id}/retry'
        response = self._wrapper(method="post", url=url, force_auth=True)
        if response.status_code == 200:
            return bool(response.json().get('retried'))
        if response.status_code == 401:
            raise AuthenticationError(f'Failed to retry metadata replication outbox entry: authentication failed')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to retry metadata replication outbox entry: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to retry metadata replication outbox entry: not found')
        raise ResponseCodeError(
            f'Failed to retry metadata replication outbox entry: response code: {response.status_code} is not '
            f'200 (OK): {response.text}')

    def get_data_replication_outbox(self, database_id: str) -> List[DataReplicationOutboxEntry]:
        """
        List persisted tuple replication notifications and their retry state for a database.

        :param database_id: The database id.

        :returns: List of data replication outbox entries, if successful.

        :raises AuthenticationError: If authentication failed or is missing.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database does not exist.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/replication/outbox'
        response = self._wrapper(method="get", url=url, force_auth=True)
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[DataReplicationOutboxEntry]).validate_python(body)
        if response.status_code == 401:
            raise AuthenticationError(f'Failed to get data replication outbox: authentication failed')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to get data replication outbox: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get data replication outbox: not found')
        raise ResponseCodeError(f'Failed to get data replication outbox: response code: {response.status_code} '
                                f'is not 200 (OK): {response.text}')

    def retry_data_replication_outbox(self, database_id: str) -> int:
        """
        Retry all due tuple replication notifications for a database.

        :param database_id: The database id.

        :returns: Number of retried entries, if successful.

        :raises AuthenticationError: If authentication failed or is missing.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database does not exist.
        :raises ResponseCodeError: If something went wrong with the retry.
        """
        url = f'/api/v1/database/{database_id}/replication/outbox/retry'
        response = self._wrapper(method="post", url=url, force_auth=True)
        if response.status_code == 200:
            return int(response.json().get('retried'))
        if response.status_code == 401:
            raise AuthenticationError(f'Failed to retry data replication outbox: authentication failed')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to retry data replication outbox: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to retry data replication outbox: not found')
        raise ResponseCodeError(f'Failed to retry data replication outbox: response code: {response.status_code} '
                                f'is not 200 (OK): {response.text}')

    def retry_data_replication_outbox_entry(self, database_id: str, entry_id: str) -> bool:
        """
        Retry one tuple replication notification by id.

        :param database_id: The database id.
        :param entry_id: The data replication outbox entry id.

        :returns: Whether the entry was retried.

        :raises AuthenticationError: If authentication failed or is missing.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database or outbox entry does not exist.
        :raises ResponseCodeError: If something went wrong with the retry.
        """
        url = f'/api/v1/database/{database_id}/replication/outbox/{entry_id}/retry'
        response = self._wrapper(method="post", url=url, force_auth=True)
        if response.status_code == 200:
            return bool(response.json().get('retried'))
        if response.status_code == 401:
            raise AuthenticationError(f'Failed to retry data replication outbox entry: authentication failed')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to retry data replication outbox entry: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to retry data replication outbox entry: not found')
        raise ResponseCodeError(
            f'Failed to retry data replication outbox entry: response code: {response.status_code} is not '
            f'200 (OK): {response.text}')

    def create_table(self, database_id: str, name: str, is_public: bool, is_schema_public: bool, dataframe: DataFrame,
                     description: str = None, with_data: bool = True) -> TableBrief:
        """
        Updates the database owner of a database with the given database id.

        :param database_id: The database id.
        :param name: The name of the created table.
        :param is_public: The visibility of the data. If set to `True` the data will be publicly visible.
        :param is_schema_public: The visibility of the schema metadata. If set to `True` the schema metadata will be publicly visible.
        :param dataframe: The `pandas` dataframe.
        :param description: The description of the created table. Optional.
        :param with_data: If set to `True`, the data will be included in the new table. Optional. Default: `True`.

        :returns: The table, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database does not exist.
        :raises NameExistsError: If a table with this name already exists.
        :raises ServiceConnectionError: If something went wrong with the connection to the data service.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the creation.
        """
        url = f'/api/v1/database/{database_id}/table'
        columns, constraints = dataframe_to_table_definition(dataframe)
        response = self._wrapper(method="post", url=url, force_auth=True,
                                 payload=CreateTable(name=name, is_public=is_public, is_schema_public=is_schema_public,
                                                     description=description, columns=columns, constraints=constraints))
        if response.status_code == 201:
            body = response.json()
            table = TableBrief.model_validate(body)
            if with_data:
                self.import_table_data(database_id=database_id,
                                       table_id=table.id,
                                       dataframe=dataframe.reset_index())
            return table
        if response.status_code == 400:
            raise MalformedError(f'Failed to create table: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to create table: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to create table: not found')
        if response.status_code == 409:
            raise NameExistsError(f'Failed to create table: table name exists')
        if response.status_code == 502:
            raise ServiceConnectionError(f'Failed to create table: failed to establish connection to data service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to create table: failed to create table in data service')
        raise ResponseCodeError(f'Failed to create table: response code: {response.status_code} is not '
                                f'201 (CREATED): {response.text}')

    def get_tables(self, database_id: str) -> List[TableBrief]:
        """
        Get all tables.

        :param database_id: The database id.

        :returns: List of tables, if successful.

        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database does not exist.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/table'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[TableBrief]).validate_python(body)
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to get tables: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get tables: database not found')
        raise ResponseCodeError(f'Failed to get tables: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_table(self, database_id: str, table_id: str) -> Table:
        """
        Get a table with the given database id and table id.

        :param database_id: The database id.
        :param table_id: The table id.

        :returns: List of tables, if successful.

        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the table does not exist.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/table/{table_id}'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return Table.model_validate(body)
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to find table: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to find table: not found')
        raise ResponseCodeError(f'Failed to find table: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def delete_table(self, database_id: str, table_id: str) -> None:
        """
        Delete a table with the given database id and table id.

        :param database_id: The database id.
        :param table_id: The table id.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the container does not exist.
        :raises ServiceConnectionError: If something went wrong with the connection to the data service.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the deletion.
        """
        url = f'/api/v1/database/{database_id}/table/{table_id}'
        response = self._wrapper(method="delete", url=url, force_auth=True)
        if response.status_code == 202:
            return
        if response.status_code == 400:
            raise MalformedError(f'Failed to delete table: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to delete table: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to delete table: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(f'Failed to delete table: failed to establish connection to search service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to delete table: failed to delete in search service')
        raise ResponseCodeError(f'Failed to delete table: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def delete_container(self, container_id: str) -> None:
        """
        Deletes a container with the given id. Note that this does not delete the container, but deletes the entry in the
        metadata database. The container still needs to be removed, e.g. `docker container stop hash` and then
        `docker container rm hash`.

        :param container_id: The container id.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the container does not exist.
        :raises ResponseCodeError: If something went wrong with the deletion.
        """
        url = f'/api/v1/container/{container_id}'
        response = self._wrapper(method="delete", url=url, force_auth=True)
        if response.status_code == 202:
            return
        if response.status_code == 400:
            raise MalformedError(f'Failed to delete container: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to delete container: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to delete container: not found')
        raise ResponseCodeError(f'Failed to delete container: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def get_table_history(self, database_id: str, table_id: str, size: int = 100) -> [History]:
        """
        Get the table history of insert/delete operations.

        :param database_id: The database id.
        :param table_id: The table id.
        :param size: The number of operations. Optional. Default: `100`.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the table does not exist.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/table/{table_id}/history?size={size}'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[History]).validate_python(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to get table history: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to get table history: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get table history: not found')
        if response.status_code == 503:
            raise ServiceError(f'Failed to get table history: failed to establish connection with metadata service')
        raise ResponseCodeError(f'Failed to get table history: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_views(self, database_id: str) -> List[ViewBrief]:
        """
        Gets views of a database with the given database id.

        :param database_id: The database id.

        :returns: The list of views, if successful.

        :raises NotExistsError: If the container does not exist.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/view'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[ViewBrief]).validate_python(body)
        if response.status_code == 404:
            raise NotExistsError(f'Failed to find views: not found')
        raise ResponseCodeError(f'Failed to find views: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_view(self, database_id: str, view_id: str) -> View:
        """
        Get a view of a database with the given database id and view id.

        :param database_id: The database id.
        :param view_id: The view id.

        :returns: The view, if successful.

        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the container does not exist.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/view/{view_id}'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return View.model_validate(body)
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to find view: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to find view: not found')
        raise ResponseCodeError(f'Failed to find view: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def update_view(self, database_id: str, view_id: str, is_public: bool, is_schema_public: bool) -> ViewBrief:
        """
        Get a view of a database with the given database id and view id.

        :param database_id: The database id.
        :param view_id: The view id.
        :param is_public: If set to `True`, the view data is publicly visible.
        :param is_schema_public: If set to `True`, the view schema is publicly visible.

        :returns: The view, if successful.

        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the container does not exist.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/view/{view_id}'
        response = self._wrapper(method="put", url=url, force_auth=True, payload=UpdateView(is_public=is_public,
                                                                                            is_schema_public=is_schema_public))
        if response.status_code == 202:
            body = response.json()
            return ViewBrief.model_validate(body)
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to update view: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to update view: not found')
        raise ResponseCodeError(f'Failed to update view: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def create_view(self, database_id: str, name: str, query: QueryDefinition, is_public: bool,
                    is_schema_public: bool) -> ViewBrief:
        """
        Create a view in a database with the given database id.

        :param database_id: The database id.
        :param name: The name of the created view.
        :param query: The query definition of the view.
        :param is_public: The visibility of the data. If set to `True` the data will be publicly visible. Optional. Default: `True`.
        :param is_schema_public: The visibility of the schema metadata. If set to `True` the schema metadata will be publicly visible. Optional. Default: `True`.

        :returns: The created view, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database does not exist.
        :raises ExternalSystemError: If the mapped view creation query is erroneous.
        :raises ServiceConnectionError: If something went wrong with the connection to the search service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        database = self.get_database(database_id=database_id)
        subset = query_to_subset(database, self.get_image(database.container.image.id), query)
        url = f'/api/v1/database/{database_id}/view'
        response = self._wrapper(method="post", url=url, force_auth=True,
                                 payload=CreateView(name=name, query=subset, is_public=is_public,
                                                    is_schema_public=is_schema_public))
        if response.status_code == 201:
            body = response.json()
            return ViewBrief.model_validate(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to create view: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to create view: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to create view: not found')
        if response.status_code == 423:
            raise ExternalSystemError(f'Failed to create view: mapped invalid query: {response.text}')
        if response.status_code == 502:
            raise ServiceConnectionError(f'Failed to create view: failed to establish connection to search service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to create view: failed to save in search service')
        raise ResponseCodeError(f'Failed to create view: response code: {response.status_code} is not '
                                f'201 (CREATED): {response.text}')

    def delete_view(self, database_id: str, view_id: str) -> None:
        """
        Deletes a view in a database with the given database id and view id.

        :param database_id: The database id.
        :param view_id: The view id.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the container does not exist.
        :raises ExternalSystemError: If the mapped view deletion query is erroneous.
        :raises ServiceConnectionError: If something went wrong with the connection to the search service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the deletion.
        """
        url = f'/api/v1/database/{database_id}/view/{view_id}'
        response = self._wrapper(method="delete", url=url, force_auth=True)
        if response.status_code == 202:
            return
        if response.status_code == 400:
            raise MalformedError(f'Failed to delete view: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to delete view: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to delete view: not found')
        if response.status_code == 423:
            raise ExternalSystemError(f'Failed to delete view: mapped invalid delete query')
        if response.status_code == 502:
            raise ServiceConnectionError(f'Failed to delete view: failed to establish connection to search service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to delete view: failed to save in search service')
        raise ResponseCodeError(f'Failed to delete view: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def get_view_data(self, database_id: str, view_id: str, page: int = 0, size: int = 1000000) -> DataFrame:
        """
        Get data of a view in a database with the given database id and view id.

        :param database_id: The database id.
        :param view_id: The view id.
        :param page: The result pagination number. Optional. Default: `0`.
        :param size: The result pagination size. Optional. Default: `1000000`.

        :returns: The view data, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the view does not exist.
        :raises ExternalSystemError: If the mapped view selection query is erroneous.
        :raises ServiceError: If something went wrong with obtaining the information in the metadata service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/view/{view_id}/data'
        params = []
        if page is not None and size is not None:
            params.append(('page', page))
            params.append(('size', size))
        response = self._wrapper(method="get", url=url, params=params, headers={'Accept': 'application/json'})
        if response.status_code == 200:
            return DataFrame.from_records(response.json())
        if response.status_code == 400:
            raise MalformedError(f'Failed to get view data: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to get view data: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get view data: not found')
        if response.status_code == 409:
            raise ExternalSystemError(f'Failed to get view data: mapping failed: {response.text}')
        if response.status_code == 503:
            raise ServiceError(f'Failed to get view data: data service failed to establish connection to '
                               f'metadata service')
        raise ResponseCodeError(f'Failed to get view data: response code: {response.status_code} is not '
                                f'200 (OK):{response.text}')

    def get_table_data(self, database_id: str, table_id: str, page: int = 0, size: int = 1000000,
                       timestamp: datetime.datetime = None) -> DataFrame:
        """
        Get data of a table in a database with the given database id and table id.

        :param database_id: The database id.
        :param table_id: The table id.
        :param page: The result pagination number. Optional. Default: `0`.
        :param size: The result pagination size. Optional. Default: `1000000`.
        :param timestamp: The query execution time. Optional.

        :returns: The table data, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the table does not exist.
        :raises ServiceError: If something went wrong with obtaining the information in the metadata service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/table/{table_id}/data'
        params = []
        if page is not None and size is not None:
            params.append(('page', page))
            params.append(('size', size))
        if timestamp is not None:
            params.append(('timestamp', timestamp.strftime("%Y-%m-%dT%H:%M:%SZ")))
        response = self._wrapper(method="get", url=url, params=params, headers={'Accept': 'application/json'})
        if response.status_code == 200:
            return DataFrame.from_records(response.json())
        if response.status_code == 400:
            raise MalformedError(f'Failed to get table data: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to get table data: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get table data: not found')
        if response.status_code == 503:
            raise ServiceError(f'Failed to get table data: data service failed to establish connection to '
                               f'metadata service')
        raise ResponseCodeError(f'Failed to get table data: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def create_table_data(self, database_id: str, table_id: str, data: dict) -> None:
        """
        Insert data into a table in a database with the given database id and table id.

        :param database_id: The database id.
        :param table_id: The table id.
        :param data: The data dictionary to be inserted into the table with the form column=value of the table.

        :raises MalformedError: If the payload is rejected by the service (e.g. LOB could not be imported).
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the table does not exist.
        :raises ServiceError: If something went wrong with obtaining the information in the metadata service.
        :raises ResponseCodeError: If something went wrong with the insert.
        """
        url = f'/api/v1/database/{database_id}/table/{table_id}/data'
        response = self._wrapper(method="post", url=url, force_auth=True, payload=Tuple(data=data))
        if response.status_code == 201:
            return
        if response.status_code == 400:
            raise MalformedError(f'Failed to insert table data: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to insert table data: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to insert table data: not found')
        if response.status_code == 503:
            raise ServiceError(
                f'Failed to insert table data: data service failed to establish connection to metadata service')
        raise ResponseCodeError(f'Failed to insert table data: response code: {response.status_code} is not '
                                f'201 (CREATED): {response.text}')

    def _upload(self, dataframe: DataFrame) -> str:
        """
        Uploads a pandas DataFrame to the S3 filesystem.

        :param dataframe: The dataframe to be uploaded.

        :returns: The S3 key if successful.

        :raises ResponseCodeError: If something went wrong with the insert.
        """
        buffer = BytesIO()
        dataframe.to_csv(path_or_buf=buffer, header=True, index=False)
        filename = f'{uuid4()}.csv'
        url = f'/api/v1/upload'
        response = self._wrapper(method="post", url=url, force_auth=True,
                                 files={'file': (filename, buffer.getvalue())})
        if response.status_code in (201, 204):
            s3_key = response.headers.get('X-S3-Key') or response.headers.get('x-s3-key')
            if s3_key:
                return s3_key
            if response.content:
                body = response.json()
                return UploadResponse.model_validate(body).s3_key
            raise ResponseCodeError('Failed to upload: missing X-S3-Key header and response body')
        raise ResponseCodeError(f'Failed to upload: response code: {response.status_code} is not '
                                f'201 (CREATED) or 204 (NO CONTENT): {response.text}')

    def import_table_data(self, database_id: str, table_id: str, dataframe: DataFrame) -> None:
        """
        Import a csv dataset from a file into a table in a database with the given database id and table id. ATTENTION:
        the import is column-ordering sensitive! The csv dataset must have the same columns in the same order as the
        target table.

        :param database_id: The database id.
        :param table_id: The table id.
        :param dataframe: The pandas dataframe.

        :raises MalformedError: If the payload is rejected by the service (e.g. LOB could not be imported).
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the table does not exist.
        :raises ServiceError: If something went wrong with obtaining the information in the metadata service.
        :raises ResponseCodeError: If something went wrong with the insert.
        """

        url = f'/api/v1/database/{database_id}/table/{table_id}/data/import'
        response = self._wrapper(method="post", url=url, force_auth=True,
                                 payload=Import(location=self._upload(dataframe), separator=',', quote='"', header=True,
                                                line_termination='\n'))
        if response.status_code == 202:
            return
        if response.status_code == 400:
            raise MalformedError(f'Failed to import table data: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to import table data: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to import table data: not found')
        if response.status_code == 503:
            raise ServiceError(
                f'Failed to insert table data: data service failed to establish connection to metadata service')
        raise ResponseCodeError(f'Failed to import table data: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def analyse_schema(self, dataframe: DataFrame, image_id: str = None) -> SchemaAnalysis:
        """Upload and analyse a CSV using the selected database engine image.

        If image_id is omitted, use the unique default or sole registered image.
        The response includes engine-specific types, CSV settings and key candidates.
        """
        if image_id is None:
            images = self.get_images()
            defaults = [image for image in images if image.default]
            if len(defaults) == 1:
                image_id = defaults[0].id
            elif not defaults and len(images) == 1:
                image_id = images[0].id
            else:
                raise RequestError('Select image_id explicitly: no unambiguous default image is available')
        key = self._upload(dataframe)
        response = self._wrapper(method="get",
                                 url=f'/api/v1/image/{quote(image_id, safe="")}/analyse/schema/{quote(key, safe="")}',
                                 force_auth=True)
        if response.status_code == 200:
            return SchemaAnalysis.model_validate(response.json())
        if response.status_code == 400:
            raise MalformedError('Failed to analyse schema: invalid dataset or image')
        if response.status_code == 403:
            raise ForbiddenError('Failed to analyse schema: access denied')
        if response.status_code == 404:
            raise NotExistsError('Failed to analyse schema: image or uploaded file not found')
        if response.status_code == 503:
            raise ServiceConnectionError('Failed to analyse schema: metadata or storage unavailable')
        raise ResponseCodeError(f'Failed to analyse schema: HTTP {response.status_code}')

    def analyse_datatypes(self, dataframe: DataFrame, enum: bool = None, enum_tol: int = None,
                          image_id: str = None) -> DatatypeAnalysis:
        """Analyse CSV types through analyse_schema, retaining the datatype result type.

        Legacy enum/enum_tol switches are unsupported by the current schema API.
        Use analyse_schema to read the CSV settings and detected constraints.
        """
        if enum is not None or enum_tol is not None:
            raise RequestError('enum/enum_tol are unsupported by the schema API; use analyse_schema()')
        schema = self.analyse_schema(dataframe, image_id)
        return DatatypeAnalysis(separator=schema.delimiter, line_termination=schema.newline_delimiter,
                                columns={column.name: column.datatype for column in schema.columns})

    def analyse_keys(self, dataframe: DataFrame, image_id: str = None) -> KeyAnalysis:
        """Return server-detected key candidates ranked by distinct non-null values.

        Use analyse_schema for the complete constraint information. Column names
        must be unique strings so that the server result maps back to the dataframe.
        """
        if not dataframe.columns.is_unique or not all(isinstance(name, str) for name in dataframe.columns):
            raise RequestError('Key analysis requires unique string column names')
        schema = self.analyse_schema(dataframe, image_id)
        keys = {}
        for column in schema.columns:
            if column.primary_key:
                if column.name not in dataframe.columns:
                    raise ResponseCodeError('Schema response contains an unknown key column')
                keys[column.name] = int(dataframe[column.name].nunique())
        return KeyAnalysis(keys=keys)

    def analyse_table_statistics(self, database_id: str, table_id: str) -> TableStatistics:
        """
        Analyses the numerical contents of a table in a database with the given database id and table id.

        :param database_id: The database id.
        :param table_id: The table id.

        :returns: The table statistics, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises NotExistsError: If the file was not found by the Analyse Service.
        :raises ServiceConnectionError: If something went wrong with the connection to the metadata service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the analysis.
        """
        url = f'/api/v1/database/{database_id}/table/{table_id}/statistic'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return TableStatistics.model_validate(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to analyse table statistics: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError('Failed to analyse table statistics: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to analyse table statistics: separator error')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to analyse table statistics: data service failed to establish connection to metadata service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to analyse table statistics: failed to save statistic in search service')
        raise ResponseCodeError(f'Failed to analyse table statistics: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def update_table_statistics(self, database_id: str, table_id: str) -> None:
        """
        Updates the numerical contents of a table in a database with the given database id and table id.

        :param database_id: The database id.
        :param table_id: The table id.

        :raises MalformedError: If the payload is rejected by the service.
        :raises NotExistsError: If the file was not found by the Analyse Service.
        :raises ServiceConnectionError: If something went wrong with the connection to the metadata service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the analysis.
        """
        url = f'/api/v1/database/{database_id}/table/{table_id}/statistic'
        response = self._wrapper(method="put", url=url)
        if response.status_code == 202:
            return None
        if response.status_code == 400:
            raise MalformedError(f'Failed to update table statistics: {response.text}')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to update table statistics: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to update table statistics: data service failed to establish connection to metadata service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to update table statistics: failed to save statistic in search service')
        raise ResponseCodeError(f'Failed to update table statistics: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def update_table_data(self, database_id: str, table_id: str, data: dict, keys: dict) -> None:
        """
        Update data in a table in a database with the given database id and table id.

        :param database_id: The database id.
        :param table_id: The table id.
        :param data: The data dictionary to be updated into the table with the form column=value of the table.
        :param keys: The key dictionary matching the rows in the form column=value.

        :raises MalformedError: If the payload is rejected by the service (e.g. LOB data could not be imported).
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the table does not exist.
        :raises ServiceError: If something went wrong with obtaining the information in the metadata service.
        :raises ResponseCodeError: If something went wrong with the update.
        """
        url = f'/api/v1/database/{database_id}/table/{table_id}/data'
        response = self._wrapper(method="put", url=url, force_auth=True, payload=TupleUpdate(data=data, keys=keys))
        if response.status_code == 202:
            return
        if response.status_code == 400:
            raise MalformedError(f'Failed to update table data: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to update table data: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to update table data: not found')
        if response.status_code == 503:
            raise ServiceError(
                f'Failed to update table data: data service failed to establish connection to metadata service')
        raise ResponseCodeError(f'Failed to update table data: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def delete_table_data(self, database_id: str, table_id: str, keys: dict) -> None:
        """
        Delete data in a table in a database with the given database id and table id.

        :param database_id: The database id.
        :param table_id: The table id.
        :param keys: The key dictionary matching the rows in the form column=value.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the table does not exist.
        :raises ServiceError: If something went wrong with obtaining the information in the metadata service.
        :raises ResponseCodeError: If something went wrong with the deletion.
        """
        url = f'/api/v1/database/{database_id}/table/{table_id}/data'
        response = self._wrapper(method="delete", url=url, force_auth=True, payload=TupleDelete(keys=keys))
        if response.status_code == 202:
            return
        if response.status_code == 400:
            raise MalformedError(f'Failed to delete table data: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to delete table data: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to delete table data: not found')
        if response.status_code == 503:
            raise ServiceError(
                f'Failed to update table data: data service failed to establish connection to metadata service')
        raise ResponseCodeError(f'Failed to delete table data: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def get_table_data_count(self, database_id: str, table_id: str, timestamp: datetime.datetime = None) -> int:
        """
        Get data count of a table in a database with the given database id and table id.

        :param database_id: The database id.
        :param table_id: The table id.
        :param timestamp: The query execution time. Optional.

        :returns: The result of the view query, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the table does not exist.
        :raises ExternalSystemError: If the mapped view selection query is erroneous.
        :raises ServiceError: If something went wrong with obtaining the information in the metadata service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/table/{table_id}/data'
        params = []
        if timestamp is not None:
            params.append(('timestamp', timestamp.strftime("%Y-%m-%dT%H:%M:%SZ")))
        response = self._wrapper(method="head", url=url, params=params)
        if response.status_code == 200:
            return int(response.headers.get('X-Count'))
        if response.status_code == 400:
            raise MalformedError(f'Failed to count table data: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to count table data: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to count table data: not found')
        if response.status_code == 409:
            raise ExternalSystemError(f'Failed to count table data: mapping failed: {response.text}')
        if response.status_code == 503:
            raise ServiceError(
                f'Failed to count table data: data service failed to establish connection to metadata service')
        raise ResponseCodeError(f'Failed to count table data: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_view_data_count(self, database_id: str, view_id: str) -> int:
        """
        Get data count of a view in a database with the given database id and view id.

        :param database_id: The database id.
        :param view_id: The view id.

        :returns: The result count of the view query, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the view does not exist.
        :raises ExternalSystemError: If the mapped view selection query is erroneous.
        :raises ServiceError: If something went wrong with obtaining the information in the metadata service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/view/{view_id}/data'
        response = self._wrapper(method="head", url=url)
        if response.status_code == 200:
            return int(response.headers.get('X-Count'))
        if response.status_code == 400:
            raise MalformedError(f'Failed to count view data: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to count view data: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to count view data: not found')
        if response.status_code == 409:
            raise ExternalSystemError(f'Failed to count view data: mapping failed: {response.text}')
        if response.status_code == 503:
            raise ServiceError(
                f'Failed to count view data: data service failed to establish connection to metadata service')
        raise ResponseCodeError(f'Failed to count view data: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_database_access(self, database_id: str) -> AccessType:
        """
        Get the authenticated user's effective database access.

        :param database_id: The database id.

        :returns: The access type, if successful.

        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the container does not exist.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/access'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return DatabaseAccess.model_validate(body).type
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to get database access: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get database access: not found')
        raise ResponseCodeError(f'Failed to get database access: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def create_database_access(self, database_id: str, username: str, type: AccessType) -> AccessType:
        """
        Create access to a database with the given database id and username.

        :param database_id: The database id.
        :param username: The username.
        :param type: The access type.

        :returns: The access type, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database or user does not exist.
        :raises ServiceConnectionError: If something went wrong with the connection to the data service.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/access/{username}'
        response = self._wrapper(method="post", url=url, force_auth=True, payload=CreateAccess(type=type))
        if response.status_code == 202:
            return type
        if response.status_code == 400:
            raise MalformedError(f'Failed to create database access: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to create database access: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to create database access: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to create database access: failed to establish connection to data service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to create database access: failed to create access in data service')
        raise ResponseCodeError(f'Failed to create database access: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def update_database_access(self, database_id: str, username: str, type: AccessType) -> AccessType:
        """
        Updates the access for a user to a database with the given database id and username.

        :param database_id: The database id.
        :param username: The username.
        :param type: The access type.

        :returns: The access type, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database or user does not exist.
        :raises ServiceConnectionError: If something went wrong with the connection to the data service.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/access/{username}'
        response = self._wrapper(method="put", url=url, force_auth=True, payload=UpdateAccess(type=type))
        if response.status_code == 202:
            return type
        if response.status_code == 400:
            raise MalformedError(f'Failed to update database access: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to update database access: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to update database access: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to update database access: failed to establish connection to data service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to update database access: failed to update access in data service')
        raise ResponseCodeError(f'Failed to update database access: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def delete_database_access(self, database_id: str, username: str) -> None:
        """
        Deletes the access for a user to a database with the given database id and username.

        :param database_id: The database id.
        :param username: The username.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database or user does not exist.
        :raises ServiceConnectionError: If something went wrong with the connection to the data service.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/access/{username}'
        response = self._wrapper(method="delete", url=url, force_auth=True)
        if response.status_code == 202:
            return
        if response.status_code == 400:
            raise MalformedError(f'Failed to delete database access: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to delete database access: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to delete database access: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to delete database access: failed to establish connection to data service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to delete database access: failed to delete access in data service')
        raise ResponseCodeError(f'Failed to delete database access: response code: {response.status_code} is not '
                                f'201 (CREATED): {response.text}')

    def create_subset(self, database_id: str, query: QueryDefinition, page: int = 0, size: int = 1000000,
                      timestamp: datetime.datetime = None) -> DataFrame:
        """
        Executes a SQL query in a database where the current user has at least read access with the given database id.
        The result set can be paginated with setting page and size (both). Historic data can be queried by setting
        timestamp.

        The `query` parameter can be difficult to set for complex subsets involving joins. We give a full example:

        ```python
        from dbrepo.api.dto import QueryDefinition, JoinDefinition, JoinType, ConditionalDefinition, FilterDefinition, \
            FilterType, OrderDefinition, OrderType

        query = QueryDefinition(datasources=["some_table"],
                                columns=["some_table.id", "some_table.username", "other_table.city"],
                                joins=[JoinDefinition(type=JoinType.INNER,
                                                      datasource="other_table",
                                                      conditionals=[ConditionalDefinition(
                                                          column="some_table.username",
                                                          foreign_column="other_table.username")])],
                                filters=[FilterDefinition(type=FilterType.WHERE,
                                                          column="some_table.age",
                                                          operator=">",
                                                          value="18"),
                                         FilterDefinition(type=FilterType.AND),
                                         FilterDefinition(type=FilterType.WHERE,
                                                          column="some_table.zip",
                                                          operator="=",
                                                          value="1040")],
                                orders=[OrderDefinition(column="some_table.username", direction=OrderType.ASC)])
        ```

        :param database_id: The database id.
        :param query: The query definition.
        :param page: The result pagination number. Optional. Default: `0`.
        :param size: The result pagination size. Optional. Default: `1000000`.
        :param timestamp: The timestamp at which the data validity is set. Optional. Default: <current timestamp>.

        :returns: The result set, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database, table or user does not exist.
        :raises QueryStoreError: The query store rejected the query.
        :raises FormatNotAvailable: The subset query contains non-supported keywords.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        database = self.get_database(database_id=database_id)
        subset = query_to_subset(database, self.get_image(database.container.image.id), query)
        params = []
        if page is not None and size is not None:
            params.append(('page', page))
            params.append(('size', size))
        if timestamp is not None:
            params.append(('timestamp', timestamp.strftime("%Y-%m-%dT%H:%M:%SZ")))
        url = f'/api/v1/database/{database_id}/subset'
        response = self._wrapper(method="post", url=url, headers={"Accept": "application/json"}, params=params,
                                 payload=subset)
        if response.status_code == 201:
            logging.info(f'Created subset with id: {response.headers["X-Id"]}')
            return DataFrame.from_records(response.json())
        if response.status_code == 400:
            raise MalformedError(f'Failed to create subset: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to create subset: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to create subset: not found')
        if response.status_code == 417:
            raise QueryStoreError(f'Failed to create subset: query store rejected query')
        if response.status_code == 501:
            raise FormatNotAvailable(f'Failed to create subset: contains non-supported keywords: {response.text}')
        if response.status_code == 503:
            raise ServiceError(f'Failed to create subset: failed to establish connection with data database')
        raise ResponseCodeError(f'Failed to create subset: response code: {response.status_code} is not '
                                f'201 (CREATED): {response.text}')

    def get_subset_data(self, database_id: str, subset_id: str, page: int = 0, size: int = 1000000) -> DataFrame:
        """
        Re-executes a query in a database with the given database id and query id.
        A verified result hash does not guarantee row order. For position-sensitive splits,
        order by a unique key and retain split membership.

        :param database_id: The database id.
        :param subset_id: The subset id.
        :param page: The result pagination number. Optional. Default: `0`.
        :param size: The result pagination size. Optional. Default: `1000000`.

        :returns: The subset data, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database, query or user does not exist.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/subset/{subset_id}/data'
        if page is not None and size is not None:
            url += f'?page={page}&size={size}'
        response = self._wrapper(method="get", url=url, headers={'Accept': 'application/json'})
        if response.status_code == 200:
            return DataFrame.from_records(response.json())
        if response.status_code == 400:
            raise MalformedError(f'Failed to get query data: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to get query data: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get query data: not found')
        if response.status_code == 503:
            raise ServiceError(f'Failed to get query data: failed to establish connection with data database')
        raise ResponseCodeError(f'Failed to get query data: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_subset_data_count(self, database_id: str, subset_id: str) -> int:
        """
        Re-executes a query in a database with the given database id and query id and only counts the results.

        :param database_id: The database id.
        :param subset_id: The subset id.

        :returns: The result set, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database, query or user does not exist.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/subset/{subset_id}/data'
        response = self._wrapper(method="head", url=url)
        if response.status_code == 200:
            return int(response.headers.get('X-Count'))
        if response.status_code == 400:
            raise MalformedError(f'Failed to get query count: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to get query count: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get query count: not found')
        if response.status_code == 503:
            raise ServiceError(f'Failed to get query count: failed to establish connection with data database')
        raise ResponseCodeError(
            f'Failed to get query count: response code: {response.status_code} is not 200 (OK)')

    def get_subset(self, database_id: str, subset_id: str) -> Query:
        """
        Get query from a database with the given database id and query id.

        :param database_id: The database id.
        :param subset_id: The subset id.

        :returns: The query, if successful.

        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database, query or user does not exist.
        :raises FormatNotAvailable: If the service could not represent the output.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/subset/{subset_id}'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return Query.model_validate(body)
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to find subset: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to find subset: not found')
        if response.status_code == 406:
            raise FormatNotAvailable(f'Failed to find subset: failed to provide acceptable representation')
        if response.status_code == 503:
            raise ServiceError(f'Failed to find subset: failed to establish connection with data database')
        raise ResponseCodeError(f'Failed to find subset: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_queries(self, database_id: str) -> List[Query]:
        """
        Get queries from a database with the given database id.

        :param database_id: The database id.

        :returns: List of queries, if successful.

        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database or user does not exist.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/subset'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[Query]).validate_python(body)
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to find queries: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to find queries: not found')
        if response.status_code == 503:
            raise ServiceError(f'Failed to find queries: failed to establish connection with data database')
        raise ResponseCodeError(f'Failed to find query: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def update_subset(self, database_id: str, subset_id: str, persist: bool) -> Query:
        """
        Save query or mark it for deletion (at a later time) in a database with the given database id and query id.

        :param database_id: The database id.
        :param subset_id: The subset id.
        :param persist: If set to `True`, the query will be saved and visible in the user interface, otherwise the query \
                is marked for deletion in the future and not visible in the user interface.

        :returns: The query, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database or user does not exist.
        :raises QueryStoreError: The query store rejected the update.
        :raises ServiceError: If something went wrong with obtaining the information in the data service.
        :raises ResponseCodeError: If something went wrong with the retrieval.
        """
        url = f'/api/v1/database/{database_id}/subset/{subset_id}'
        response = self._wrapper(method="put", url=url, force_auth=True, payload=UpdateQuery(persist=persist))
        if response.status_code == 202:
            body = response.json()
            return Query.model_validate(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to update query: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to update query: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to update query: not found')
        if response.status_code == 417:
            raise QueryStoreError(f'Failed to update query: query store rejected update')
        if response.status_code == 503:
            raise ServiceError(f'Failed to update query: failed to establish connection with data database')
        raise ResponseCodeError(f'Failed to update query: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def create_identifier(self, database_id: str, type: IdentifierType, titles: List[CreateIdentifierTitle],
                          publisher: str, creators: List[CreateIdentifierCreator], publication_year: int,
                          descriptions: List[CreateIdentifierDescription] = None,
                          funders: List[CreateIdentifierFunder] = None, licenses: List[License] = None,
                          language: Language = None, subset_id: str = None, view_id: str = None, table_id: str = None,
                          publication_day: int = None, publication_month: int = None,
                          related_identifiers: List[CreateRelatedIdentifier] = None) -> Identifier:
        """
        Create an identifier draft.

        :param database_id: The database id of the created identifier.
        :param type: The type of the created identifier.
        :param titles: The titles of the created identifier.
        :param publisher: The publisher of the created identifier.
        :param creators: The creator(s) of the created identifier.
        :param publication_year: The publication year of the created identifier.
        :param descriptions: The description(s) of the created identifier. Optional.
        :param funders: The funders(s) of the created identifier. Optional.
        :param licenses: The license(s) of the created identifier. Optional.
        :param language: The language of the created identifier. Optional.
        :param subset_id: The subset id of the created identifier. Required when type=SUBSET, otherwise invalid. Optional.
        :param view_id: The view id of the created identifier. Required when type=VIEW, otherwise invalid. Optional.
        :param table_id: The table id of the created identifier. Required when type=TABLE, otherwise invalid. Optional.
        :param publication_day: The publication day of the created identifier. Optional.
        :param publication_month: The publication month of the created identifier. Optional.
        :param related_identifiers: The related identifier(s) of the created identifier. Optional.

        :returns: The identifier, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database, table/view/subset or user does not exist.
        :raises ServiceConnectionError: If something went wrong with the connection to the search service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the creation of the identifier.
        """
        url = f'/api/v1/identifier'
        payload = CreateIdentifier(database_id=database_id, type=type, titles=titles, publisher=publisher,
                                   creators=creators, publication_year=publication_year, descriptions=descriptions,
                                   funders=funders, licenses=licenses, language=language, query_id=subset_id,
                                   view_id=view_id, table_id=table_id, publication_day=publication_day,
                                   publication_month=publication_month, related_identifiers=related_identifiers)
        response = self._wrapper(method="post", url=url, force_auth=True, payload=payload)
        if response.status_code == 201:
            body = response.json()
            return Identifier.model_validate(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to create identifier: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to create identifier: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to create identifier: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to create identifier: failed to establish connection with search service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to create identifier: failed to save in search service')
        raise ResponseCodeError(f'Failed to create identifier: response code: {response.status_code} is not '
                                f'201 (CREATED): {response.text}')

    def update_identifier(self, identifier_id: str, database_id: str, type: IdentifierType,
                          titles: List[SaveIdentifierTitle], publisher: str, creators: List[SaveIdentifierCreator],
                          publication_year: int, descriptions: List[SaveIdentifierDescription] = None,
                          funders: List[SaveIdentifierFunder] = None, licenses: List[License] = None,
                          language: Language = None, subset_id: str = None, view_id: str = None, table_id: str = None,
                          publication_day: int = None, publication_month: int = None,
                          related_identifiers: List[SaveRelatedIdentifier] = None) -> Identifier:
        """
        Update an existing identifier and update the metadata attached to it.

        :param identifier_id: The identifier id.
        :param database_id: The database id of the created identifier.
        :param type: The type of the created identifier.
        :param titles: The titles of the created identifier.
        :param publisher: The publisher of the created identifier.
        :param creators: The creator(s) of the created identifier.
        :param publication_year: The publication year of the created identifier.
        :param descriptions: The description(s) of the created identifier. Optional.
        :param funders: The funders(s) of the created identifier. Optional.
        :param licenses: The license(s) of the created identifier. Optional.
        :param language: The language of the created identifier. Optional.
        :param subset_id: The subset id of the created identifier. Required when type=SUBSET, otherwise invalid. Optional.
        :param view_id: The view id of the created identifier. Required when type=VIEW, otherwise invalid. Optional.
        :param table_id: The table id of the created identifier. Required when type=TABLE, otherwise invalid. Optional.
        :param publication_day: The publication day of the created identifier. Optional.
        :param publication_month: The publication month of the created identifier. Optional.
        :param related_identifiers: The related identifier(s) of the created identifier. Optional.

        :returns: The identifier, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database, table/view/subset or user does not exist.
        :raises ServiceConnectionError: If something went wrong with the connection to the search service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the creation of the identifier.
        """
        url = f'/api/v1/identifier/{identifier_id}'
        payload = IdentifierSave(id=identifier_id, database_id=database_id, type=type, titles=titles,
                                 publisher=publisher, creators=creators, publication_year=publication_year,
                                 descriptions=descriptions, funders=funders, licenses=licenses, language=language,
                                 query_id=subset_id, view_id=view_id, table_id=table_id,
                                 publication_day=publication_day, publication_month=publication_month,
                                 related_identifiers=related_identifiers)
        response = self._wrapper(method="put", url=url, force_auth=True, payload=payload)
        if response.status_code == 202:
            body = response.json()
            return Identifier.model_validate(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to save identifier: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to save identifier: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to save identifier: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to save identifier: failed to establish connection with search service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to save identifier: failed to update in search service')
        raise ResponseCodeError(f'Failed to save identifier: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def publish_identifier(self, identifier_id: str) -> Identifier:
        """
        Publish an identifier with the given id.

        :param identifier_id: The identifier id.

        :returns: The identifier, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the database, table/view/subset or user does not exist.
        :raises ServiceConnectionError: If something went wrong with the connection to the search service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the creation of the identifier.
        """
        url = f'/api/v1/identifier/{identifier_id}/publish'
        response = self._wrapper(method="put", url=url, force_auth=True)
        if response.status_code == 202:
            body = response.json()
            return Identifier.model_validate(body)
        if response.status_code == 400:
            raise MalformedError(f'Failed to publish identifier: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to publish identifier: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to publish identifier: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(
                f'Failed to publish identifier: failed to establish connection with search service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to publish identifier: failed to update in search service')
        raise ResponseCodeError(f'Failed to publish identifier: response code: {response.status_code} is not '
                                f'202 (ACCEPTED): {response.text}')

    def get_licenses(self) -> List[License]:
        """
        Get list of licenses allowed.

        :returns: List of licenses, if successful.
        """
        url = f'/api/v1/license'
        response = self._wrapper(method="get", url=url)
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[License]).validate_python(body)
        raise ResponseCodeError(f'Failed to get licenses: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_ontologies(self) -> List[OntologyBrief]:
        """Removed server API. Use column concept_uri/unit_uri metadata instead.

        :raises NotImplementedError: The ontology registry API was removed from the server.
        """
        raise NotImplementedError(
            "get_ontologies is unavailable: the server's ontology registry API was removed. "
            "Read concept_uri/unit_uri from get_table() columns or set them with update_table_column()."
        )

    def get_concepts(self) -> List[ConceptBrief]:
        """Removed server API. Use column concept_uri/unit_uri metadata instead.

        :raises NotImplementedError: The concept registry API was removed from the server.
        """
        raise NotImplementedError(
            "get_concepts is unavailable: the server's concept registry API was removed. "
            "Read concept_uri/unit_uri from get_table() columns or set them with update_table_column()."
        )

    def get_identifiers(self, database_id: str = None, subset_id: str = None, view_id: str = None,
                        table_id: str = None, type: IdentifierType = None, status: IdentifierStatusType = None) -> List[
        IdentifierBrief]:
        """
        Get list of identifiers, filter by the remaining optional arguments.

        :param database_id: The database id. Optional.
        :param subset_id: The subset id. Optional. Requires `database_id` to be set.
        :param view_id: The view id. Optional. Requires `database_id` to be set.
        :param table_id: The table id. Optional. Requires `database_id` to be set.
        :param type: The identifier type. Optional.
        :param status: The identifier status. Optional.

        :returns: List of brief identifiers, if successful.

        :raises NotExistsError: If the accept header is neither application/json nor application/ld+json.
        :raises FormatNotAvailable: If the service could not represent the output.
        :raises ResponseCodeError: If something went wrong with the retrieval of the identifiers.
        """
        url = f'/api/v1/identifier'
        params = []
        if database_id is not None:
            params.append(('dbid', database_id))
        if subset_id is not None:
            if database_id is None:
                raise RequestError(f'Filtering by subset_id requires database_id to be set')
            params.append(('qid', subset_id))
        if view_id is not None:
            if database_id is None:
                raise RequestError(f'Filtering by view_id requires database_id to be set')
            params.append(('vid', view_id))
        if table_id is not None:
            if database_id is None:
                raise RequestError(f'Filtering by table_id requires database_id to be set')
            params.append(('tid', table_id))
        if type is not None:
            params.append(('type', type))
        if status is not None:
            params.append(('status', status))
        response = self._wrapper(method="get", url=url, params=params, headers={'Accept': 'application/json'})
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[IdentifierBrief]).validate_python(body)
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get identifiers: requested style is not known')
        if response.status_code == 406:
            raise FormatNotAvailable(
                f'Failed to get identifiers: accept header must be application/json or application/ld+json')
        raise ResponseCodeError(f'Failed to get identifiers: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_identifier(self, identifier_id: str) -> Identifier:
        """
        Get the identifier by given id.

        :param identifier_id: The identifier id.

        :returns: The identifier, if successful.

        :raises NotExistsError: If the identifier does not exist.
        :raises ResponseCodeError: If something went wrong with the retrieval of the identifier.
        """
        url = f'/api/v1/identifier/{identifier_id}'
        response = self._wrapper(method="get", url=url, headers={'Accept': 'application/json'})
        if response.status_code == 200:
            body = response.json()
            return Identifier.model_validate(body)
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get identifier: not found')
        raise ResponseCodeError(f'Failed to get identifier: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_identifier_data(self, identifier_id: str, page: int = 0, size: int = 1000000) -> DataFrame:
        """
        Get the identifier data by given id.

        :param identifier_id: The identifier id.
        :param page: The result pagination number. Optional. Default: `0`.
        :param size: The result pagination size. Optional. Default: `1000000`.

        :returns: The identifier, if successful.

        :raises NotExistsError: If the identifier does not exist.
        :raises ResponseCodeError: If something went wrong with the retrieval of the identifier.
        """
        url = f'/api/v1/identifier/{identifier_id}'
        response = self._wrapper(method="get", url=url, headers={'Accept': 'application/json'})
        if response.status_code == 200:
            body = response.json()
            identifier = Identifier.model_validate(body)
            if identifier.type == IdentifierType.VIEW:
                return self.get_view_data(database_id=identifier.database_id, view_id=identifier.view_id, page=page,
                                          size=size)
            elif identifier.type == IdentifierType.TABLE:
                return self.get_table_data(database_id=identifier.database_id, table_id=identifier.table_id, page=page,
                                           size=size)
            elif identifier.type == IdentifierType.SUBSET:
                return self.get_subset_data(database_id=identifier.database_id, subset_id=identifier.query_id,
                                            page=page, size=size)
            raise FormatNotAvailable(f'Failed to get identifier data: type is database')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get identifier data: not found')
        if response.status_code == 406:
            raise NotExistsError(f'Failed to get identifier data: type database')
        raise ResponseCodeError(f'Failed to get identifier data: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_image(self, image_id: str) -> Image:
        """
        Get container image.

        :param image_id: The image id.

        :returns: The image, if successful.

        :raises NotExistsError: If the image does not exist.
        :raises ResponseCodeError: If something went wrong with the retrieval of the image.
        """
        url = f'/api/v1/image/{image_id}'
        response = self._wrapper(method="get", url=url, headers={'Accept': 'application/json'})
        if response.status_code == 200:
            body = response.json()
            return Image.model_validate(body)
        if response.status_code == 404:
            raise NotExistsError(f'Failed to get image: not found')
        raise ResponseCodeError(f'Failed to get image: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_images(self) -> List[ImageBrief]:
        """
        Get list of container images.

        :returns: List of images, if successful.
        """
        url = f'/api/v1/image'
        response = self._wrapper(method="get", url=url, headers={'Accept': 'application/json'})
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[ImageBrief]).validate_python(body)
        raise ResponseCodeError(f'Failed to get images: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def get_messages(self) -> List[Message]:
        """
        Get list of messages.

        :returns: List of messages, if successful.
        """
        url = f'/api/v1/message'
        response = self._wrapper(method="get", url=url, headers={'Accept': 'application/json'})
        if response.status_code == 200:
            body = response.json()
            return TypeAdapter(List[Message]).validate_python(body)
        raise ResponseCodeError(f'Failed to get messages: response code: {response.status_code} is not '
                                f'200 (OK): {response.text}')

    def update_table_column(self, database_id: str, table_id: str, column_id: str, concept_uri: str = None,
                            unit_uri: str = None) -> Column:
        """
        Update semantic information of a table column by given database id and table id and column id.

        :param database_id: The database id.
        :param table_id: The table id.
        :param column_id: The column id.
        :param concept_uri: The concept URI. Optional.
        :param unit_uri: The unit URI. Optional.

        :returns: The column, if successful.

        :raises MalformedError: If the payload is rejected by the service.
        :raises ForbiddenError: If something went wrong with the authorization.
        :raises NotExistsError: If the accept header is neither application/json nor application/ld+json.
        :raises ServiceConnectionError: If something went wrong with the connection to the search service.
        :raises ServiceError: If something went wrong with obtaining the information in the search service.
        :raises ResponseCodeError: If something went wrong with the retrieval of the identifiers.
        """
        url = f'/api/v1/database/{database_id}/table/{table_id}/column/{column_id}'
        response = self._wrapper(method="put", url=url, force_auth=True,
                                 payload=UpdateColumn(concept_uri=concept_uri, unit_uri=unit_uri))
        if response.status_code == 202:
            if response.text.strip():
                body = response.json()
                return Column.model_validate(body)
            table = self.get_table(database_id=database_id, table_id=table_id)
            for column in table.columns:
                if column.id == column_id:
                    return column
            raise NotExistsError(f'Failed to update column: column not found after update')
        if response.status_code == 400:
            raise MalformedError(f'Failed to update column: {response.text}')
        if response.status_code == 403:
            raise ForbiddenError(f'Failed to update column: not allowed')
        if response.status_code == 404:
            raise NotExistsError(f'Failed to update column: not found')
        if response.status_code == 502:
            raise ServiceConnectionError(f'Failed to update column: failed to establish connection to search service')
        if response.status_code == 503:
            raise ServiceError(f'Failed to update column: failed to save in search service')
        raise ResponseCodeError(f'Failed to update column: response code: {response.status_code} is not 202 (ACCEPTED)')
