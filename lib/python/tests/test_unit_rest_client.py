import os
import unittest

import requests_mock
from pydantic import ValidationError

from dbrepo.RestClient import RestClient
from dbrepo.api.dto import Database, Query, View
from dbrepo.api.exceptions import AuthenticationError, ForbiddenError, MalformedError, NotExistsError, ResponseCodeError


class RestClientUnitTest(unittest.TestCase):

    def test_constructor_succeeds(self):
        # test
        os.environ['REST_API_SECURE'] = 'True'
        response = RestClient()
        self.assertTrue(response.secure)

    def test_constructor_token_succeeds(self):
        with requests_mock.Mocker() as mock:
            # mock
            mock.get('/api/v1/user', json=[])
            # test
            client = RestClient(password='bar')
            client.get_users()
            self.assertEqual('bar', client.password)

    def test_whoami_anonymous_succeeds(self):
        # test
        response = RestClient().whoami()
        self.assertIsNone(response)

    def test_whoami_succeeds(self):
        # test
        response = RestClient(username="foobar").whoami()
        self.assertEqual("foobar", response)


class ReplicationContractTest(unittest.TestCase):
    database_id = '6bd39359-b154-456d-b9c2-caa516a45732'
    table_id = 'd39a0f4d-502c-47dc-b0f2-9089d8e9c935'
    job_id = '50da1d4e-8ad9-4eb9-a1d1-43c2c5e582b7'
    site = 'https://site-b.example'

    def setUp(self):
        self.client = RestClient(username='system', password='secret')

    def test_synchronise_queues_jobs_once(self):
        path = f'/api/replication/data/synchronise/database/{self.database_id}'
        with requests_mock.Mocker(case_sensitive=True) as mock:
            mock.post(path, status_code=202, json={'status': 'queued', 'tables': 2, 'jobs': [self.job_id]})
            mock.post(f'{path}/table/{self.table_id}', status_code=202, json={'status': 'queued', 'jobs': []})
            database = self.client.synchronise_database_replication(self.database_id, page_size=50)
            table = self.client.synchronise_table_replication(self.database_id, self.table_id)

            self.assertEqual(('queued', 2, [self.job_id]), (database.status, database.tables, database.jobs))
            self.assertEqual(('queued', []), (table.status, table.jobs))
            self.assertEqual(['pageSize=50', 'pageSize=100'], [r.query for r in mock.request_history])

    def test_queued_result_requires_jobs(self):
        with requests_mock.Mocker() as mock:
            mock.post(f'/api/replication/data/synchronise/database/{self.database_id}', status_code=202,
                      json={'status': 'queued', 'tables': 2})
            with self.assertRaises(ValidationError):
                self.client.synchronise_database_replication(self.database_id)

    def test_replication_credentials_and_errors(self):
        with requests_mock.Mocker() as mock:
            mock.get('/api/replication/outbox', status_code=401)
            with self.assertRaises(AuthenticationError):
                RestClient(username='admin').get_replication_outbox()
            self.assertFalse(mock.called)
            with self.assertRaises(AuthenticationError):
                RestClient(password='token').get_replication_outbox()
            self.assertEqual('Bearer token', mock.last_request.headers['Authorization'])

    def test_owner_replica_actions(self):
        owner = RestClient(username='owner', password='secret')
        path = f'/api/v1/database/{self.database_id}'
        with requests_mock.Mocker() as mock:
            mock.post(f'{path}/replicas', status_code=202, json={'status': 'queued'})
            mock.put(f'{path}/replica/privacy', status_code=204)
            self.assertEqual('queued', owner.add_database_replica(self.database_id, self.site).status)
            self.assertEqual({'replica_url': self.site}, mock.last_request.json())
            self.assertIsNone(owner.restrict_database_replica(self.database_id))
            self.assertIsNone(mock.last_request.body)
            self.assertEqual(2, mock.call_count)

    def test_owner_errors_and_required_credentials(self):
        path = f'/api/v1/database/{self.database_id}'
        with requests_mock.Mocker() as mock:
            mock.post(f'{path}/replicas', status_code=422)
            mock.put(f'{path}/replica/privacy', status_code=403)
            with self.assertRaises(AuthenticationError):
                RestClient().add_database_replica(self.database_id, self.site)
            self.assertFalse(mock.called)
            with self.assertRaises(MalformedError):
                self.client.add_database_replica(self.database_id, self.site)
            with self.assertRaises(ForbiddenError):
                self.client.restrict_database_replica(self.database_id)

    def test_replication_service_outbox(self):
        entry = {'id': self.job_id, 'operationType': 'HISTORY_SYNC', 'status': 'PENDING',
                 'targetSiteUrl': self.site, 'httpMethod': 'POST', 'payloadJson': '{}',
                 'localDatabaseId': self.database_id, 'attempts': 1, 'dependencies': None,
                 'createdAt': '2026-09-07T10:00:00Z'}
        path = '/api/replication/outbox'
        with requests_mock.Mocker() as mock:
            mock.get(path, json=[entry])
            mock.post(f'{path}/retry', json={'retried': 3})
            mock.post(f'{path}/{self.job_id}/retry', json={'retried': False})
            mock.post(f'{path}/{self.job_id}/cancel', json={**entry, 'status': 'CANCELLED',
                                                           'cancelledBy': 'system', 'cancellationReason': 'Obsolete'})
            row, = self.client.get_replication_outbox()
            self.assertEqual(('HISTORY_SYNC', self.database_id, 2026),
                             (row.operation_type, row.local_database_id, row.created_at.year))
            self.assertEqual(3, self.client.retry_replication_outbox())
            self.assertIs(self.client.retry_replication_outbox_entry(self.job_id), False)
            cancelled = self.client.cancel_replication_outbox_entry(self.job_id, 'Obsolete')
            self.assertEqual({'reason': 'Obsolete'}, mock.last_request.json())
            self.assertEqual(('CANCELLED', 'system', 'Obsolete'),
                             (cancelled.status, cancelled.cancelled_by, cancelled.cancellation_reason))

    def test_replication_service_outbox_errors(self):
        with requests_mock.Mocker() as mock:
            mock.post(f'/api/replication/outbox/{self.job_id}/retry', status_code=409)
            mock.post(f'/api/replication/outbox/{self.job_id}/cancel', status_code=404)
            with self.assertRaisesRegex(ResponseCodeError, '409'):
                self.client.retry_replication_outbox_entry(self.job_id)
            with self.assertRaises(NotExistsError):
                self.client.cancel_replication_outbox_entry(self.job_id, 'Obsolete')

    def test_replication_transports(self):
        route = {'databaseId': self.database_id, 'site': self.site, 'transport': 'REST', 'remoteDatabaseId': None}
        with requests_mock.Mocker() as mock:
            mock.get('/api/replication/transports', json={'sites': [self.site], 'rabbitmqSites': [self.site],
                                                         'routes': [route]})
            mock.put(f'/api/replication/transports/{self.database_id}', status_code=200)
            transports = self.client.get_replication_transports()
            self.assertEqual([self.site], transports.rabbitmq_sites)
            self.assertEqual(self.database_id, transports.routes[0].database_id)
            self.assertIsNone(self.client.update_replication_transport(self.database_id, self.site, 'RABBITMQ'))
            self.assertEqual({'site': self.site, 'transport': 'RABBITMQ'}, mock.last_request.json())

    def test_replication_access(self):
        path = f'/api/v1/database/{self.database_id}/replication-access'
        pending = {'database_id': self.database_id, 'database_name': 'test', 'creation_location': self.site,
                   'status': 'PENDING', 'origin_owner': None, 'local_username': None}
        mapped = {**pending, 'status': 'MAPPED', 'local_username': 'alice',
                  'origin_owner': {'site_url': self.site, 'issuer': 'issuer', 'subject': 'id', 'username': 'owner'}}
        with requests_mock.Mocker() as mock:
            mock.get('/api/v1/database/replication-access', json=[mapped])
            mock.get('/api/v1/database/replication-access/pending', json=[pending])
            mock.put(path, status_code=202, json=mapped)
            mock.post(f'{path}/reconcile', status_code=204)
            self.assertEqual('owner', self.client.get_replication_access()[0].origin_owner.username)
            self.assertIsNone(self.client.get_pending_replication_access()[0].origin_owner)
            self.assertEqual('alice', self.client.map_replication_access(self.database_id, 'alice').local_username)
            self.assertEqual({'local_username': 'alice'}, mock.last_request.json())
            self.assertIsNone(self.client.reconcile_replication_access(self.database_id))
            self.assertIsNone(mock.last_request.body)

    def test_read_replication_journal(self):
        with requests_mock.Mocker() as mock:
            mock.get(f'/api/v1/database/{self.database_id}/replication/journal',
                     json={'through': 7, 'legacyThrough': 2, 'nextAfter': 5,
                           'events': [{'method': 'POST', 'payload': {'eventSequence': 5}}]})
            page = self.client.get_replication_journal(self.database_id, after=4, through=7, limit=1)
            self.assertEqual({'after': ['4'], 'through': ['7'], 'limit': ['1']}, mock.last_request.qs)
            self.assertEqual((7, 2, 5), (page.through, page.legacy_through, page.next_after))
            self.assertEqual(5, page.events[0].payload['eventSequence'])
            self.client.get_replication_journal(self.database_id)
            self.assertNotIn('through', mock.last_request.qs)

    def test_replication_metadata(self):
        user = {'username': 'owner'}
        common = {'id': self.database_id, 'name': 'test', 'owner': user, 'internal_name': 'test',
                  'is_public': False, 'is_schema_public': False, 'creation_location': self.site}
        database = Database(**common, contact=user, replica_private=True, is_dashboard_enabled=False,
                            container={'id': '1', 'name': 'container', 'internal_name': 'container',
                                       'image': {'id': '1', 'name': 'db', 'version': '1', 'default': True}})
        self.assertTrue(database.replica_private)
        view = View(**common, database_id=self.database_id, query='SELECT 1', query_hash='hash',
                    initial_view=False, columns=[])
        self.assertEqual(self.site, view.creation_location)
        query = Query(**common, database_id=self.database_id, query='SELECT 1', query_hash='hash',
                      query_normalized='SELECT 1', is_persisted=True, type='query', result_hash='hash',
                      execution='2026-09-07T10:00:00Z', replication_revision=3)
        self.assertEqual((self.site, 3), (query.creation_location, query.replication_revision))


if __name__ == "__main__":
    unittest.main()
