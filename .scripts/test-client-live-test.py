#!/usr/bin/env python3
"""Offline checks for live-run isolation, reporting and inventory drift."""
import importlib.util
from contextlib import redirect_stdout
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import requests

spec = importlib.util.spec_from_file_location('client_live', Path(__file__).with_name('client-live-test.py'))
live = importlib.util.module_from_spec(spec)
spec.loader.exec_module(live)


class LiveRunnerTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(redirect_stdout(io.StringIO()))
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.runner = live.Runner({'endpoint':'https://example.invalid','owner':{'username':'owner','password':'owner-secret'},
                                   'peer':{'username':'peer','password':'peer-secret'}},Path(self.directory.name)/'report.json')

    def test_replication_requires_complete_success_and_keeps_blockers(self):
        from types import SimpleNamespace
        config = Path(self.directory.name) / 'sites.json'
        config.write_text('{}')
        report = config.with_name('replication.json')
        for status, exit_code, checks, expected in [
            ('PASS', 0, [{'status': 'PASS'}], 0),
            ('PASS', 0, [], 2),
            ('PASS', 0, None, 2),
            ('PASS', 0, ['invalid'], 2),
            ('PASS', 0, [{'status': 'BLOCKED'}], 2),
            ('RUNNING', 0, [{'status': 'PASS'}], 2),
            ('BLOCKED', 2, [{'status': 'BLOCKED'}], 2),
            ('FAIL', 1, [{'status': 'FAIL'}], 1),
            ('PASS', 1, [{'status': 'PASS'}], 1),
        ]:
            report.unlink(missing_ok=True)
            def execute(command, **kwargs):
                self.assertIn('--allow-writes', command)
                self.assertNotIn('--allow-faults', command)
                report.write_text(json.dumps({'status': status, 'checks': checks}))
                return SimpleNamespace(returncode=exit_code)
            with self.subTest(status=status, checks=checks), patch.object(live.subprocess, 'run', side_effect=execute):
                code, result = live.run_replication(config, report)
                self.assertEqual(expected, code)
                self.assertEqual({0: 'PASS', 1: 'FAIL', 2: 'BLOCKED'}[expected], result['status'])

    def test_replication_never_overwrites_existing_evidence_or_configuration(self):
        config = Path(self.directory.name) / 'sites.json'
        config.write_text('private configuration')
        with patch.object(live.subprocess, 'run') as execute:
            with self.assertRaises(ValueError): live.run_replication(config, config)
            execute.assert_not_called()
        self.assertEqual('private configuration', config.read_text())

    def test_replication_faults_are_explicit_and_missing_results_stay_blocked(self):
        from types import SimpleNamespace
        config = Path(self.directory.name) / 'sites.json'
        report = config.with_name('replication.json')
        with patch.object(live.subprocess, 'run', return_value=SimpleNamespace(returncode=0)) as execute:
            code, _ = live.run_replication(config, report, allow_faults=True)
            self.assertEqual(2, code)
            self.assertIn('--allow-faults', execute.call_args.args[0])

    def response(self, status=200, body=None):
        response = requests.Response()
        response.status_code = status
        response._content = json.dumps(body if body is not None else []).encode()
        response.headers['Content-Type'] = 'application/json'
        return response

    def test_catalog_cases_assert_removed_sdk_contract_without_http(self):
        step = self.runner.step
        def catalog_only(name, action, **kwargs):
            if name in ('catalog.get_units', 'catalog.get_ontologies', 'catalog.get_concepts'):
                return step(name, action, **kwargs)
            if name == 'catalog.get_databases_count': raise StopIteration
        with patch.object(self.runner, 'step', side_effect=catalog_only), patch.object(requests, 'request') as request:
            with self.assertRaises(StopIteration): self.runner.run()
        request.assert_not_called()
        report = json.loads(self.runner.output.read_text())
        self.assertEqual(3, len(report['cases']))
        self.assertTrue(all(case['status'] == 'passed' and case['contract'] == 'removed_sdk_method' for case in report['cases']))
        self.assertEqual([], report['requests'])
        self.assertTrue(all(name in self.runner.methods for name in ('get_units', 'get_ontologies', 'get_concepts')))

    def test_removed_catalog_rejects_silent_success_and_unexplained_errors(self):
        for method in ('get_units', 'get_ontologies', 'get_concepts'):
            for behavior in ({'return_value': []}, {'side_effect': NotImplementedError('Not implemented')},
                             {'side_effect': requests.ConnectionError('offline')}):
                with self.subTest(method=method, behavior=behavior), patch.object(self.runner.clients['owner'], method, **behavior):
                    self.runner.step('catalog.' + method, lambda: self.runner.removed_catalog(method))
                    self.assertEqual('failed', self.runner.results[-1]['status'])

    def test_removed_catalog_rejects_http_before_replacement_error(self):
        def call_then_raise():
            self.runner.clients['owner']._wrapper('get', '/api/v1/unit')
            raise NotImplementedError('get_units is unavailable: read concept_uri/unit_uri with get_table() or update_table_column()')
        self.runner.original_request = lambda **kwargs: self.response()
        with patch.object(requests, 'request', self.runner.transport), patch.object(self.runner.clients['owner'], 'get_units', side_effect=call_then_raise):
            self.runner.step('catalog.get_units', lambda: self.runner.removed_catalog('get_units'))
        self.assertEqual('failed', self.runner.results[-1]['status'])
        self.assertEqual(1, len(self.runner.http_calls))

    def test_column_semantics_checks_write_readback_and_clearing(self):
        from types import SimpleNamespace
        self.runner.resources = {'column': 'column'}
        cases = {}
        def record(name, action, **kwargs):
            if name.startswith('table.column.semantics'):
                cases[name] = kwargs['check']
            if name == 'upload.csv': raise StopIteration
        with patch.object(self.runner, 'step', side_effect=record):
            with self.assertRaises(StopIteration): self.runner.run()
        self.assertEqual({'table.column.semantics', 'table.column.semantics.readback',
                          'table.column.semantics.clear', 'table.column.semantics.clear.readback'}, set(cases))
        for clearing in (False, True):
            prefix = 'table.column.semantics' + ('.clear' if clearing else '')
            column = SimpleNamespace(id='column', concept_uri=None if clearing else f'https://example.invalid/{self.runner.run_id}/concept',
                                     unit_uri=None if clearing else f'https://example.invalid/{self.runner.run_id}/unit')
            table = SimpleNamespace(columns=[column])
            self.assertTrue(cases[prefix](column))
            self.assertTrue(cases[prefix + '.readback'](table))
            column.unit_uri = 'https://example.invalid/wrong'
            self.assertFalse(cases[prefix](column))
            self.assertFalse(cases[prefix + '.readback'](table))

    def test_image_update_sends_only_change_fields(self):
        self.runner.resources['image'] = 'synthetic-image'
        def step(name, action, **kwargs):
            if name == 'image.update': action()
        with patch.object(self.runner, 'http') as http:
            self.runner.admin_steps(step, lambda *args, **kwargs: None)
        method, path, payload = http.call_args.args
        self.assertEqual('PUT', method)
        self.assertEqual('/api/v1/image/synthetic-image', path)
        self.assertEqual({'registry','default_port','driver_class','dialect','jdbc_method'}, set(payload))

    def test_roles_ignore_owner_environment_and_requests_have_timeout(self):
        with patch.dict(os.environ, {'REST_API_USERNAME':'owner','REST_API_PASSWORD':'environment-secret','REST_API_ENDPOINT':'https://wrong.invalid','REST_API_SECURE':'False'}):
            peer = live.make_client(self.runner.endpoint, {'username':'peer','password':'peer-secret'})
            anonymous = live.make_client(self.runner.endpoint, {})
        self.assertEqual('peer', peer.username)
        self.assertEqual('peer-secret', peer.password)
        self.assertIsNone(anonymous.username)
        self.assertIsNone(anonymous.password)
        self.assertTrue(anonymous.secure)
        seen = []
        self.runner.original_request = lambda **kwargs: (seen.append(kwargs) or self.response())
        with patch.object(requests, 'request', self.runner.transport):
            peer.get_databases()
            anonymous.get_databases()
        self.assertEqual(('peer','peer-secret'),seen[0]['auth'])
        self.assertIsNone(seen[1]['auth'])
        self.assertEqual((5,30),seen[0]['timeout'])
        self.assertFalse(seen[0]['allow_redirects'])

    def test_failed_sdk_creation_keeps_owned_id_but_does_not_pass_coverage(self):
        self.runner.original_request = lambda **kwargs: self.response(201, {'id':'0b22324e-d06c-4876-b182-005c99e2ec41'})
        with patch.object(requests, 'request', self.runner.transport):
            self.runner.step('create',lambda:self.runner.sdk('create_database','Synthetic','container'),resource='database')
        report=json.loads(self.runner.output.read_text())
        self.assertEqual('failed',report['cases'][0]['status'])
        self.assertEqual('0b22324e-d06c-4876-b182-005c99e2ec41',report['resources']['database'])
        endpoint=next(e for e in report['endpoint_coverage'] if e['operation']=='POST /api/v1/database')
        self.assertEqual('attempted',endpoint['state'])
        self.assertNotIn('owner-secret',self.runner.output.read_text())
        self.assertEqual(0o600,self.runner.output.stat().st_mode&0o777)

    def test_skip_is_explicit_and_negative_access_does_not_pass_positive_coverage(self):
        self.runner.step('dependent',lambda:self.fail('must not execute'),need=('database',))
        self.runner.original_request=lambda **kwargs:self.response(403,{'code':'error.private'})
        with patch.object(requests,'request',self.runner.transport):
            self.runner.step('denied',lambda:self.runner.http('GET','/api/v1/database/0b22324e-d06c-4876-b182-005c99e2ec41',expected=(403,),role='anonymous'))
        report=json.loads(self.runner.output.read_text())
        self.assertEqual(['skipped','passed'],[r['status'] for r in report['cases']])
        endpoint=next(e for e in report['endpoint_coverage'] if e['operation']=='GET /api/v1/database/{id}')
        self.assertEqual('attempted',endpoint['state'])

    def test_refuses_cross_origin_requests_and_credential_urls(self):
        with self.assertRaises(ValueError):
            self.runner.transport(method='get',url='https://attacker.invalid/api/v1/database')
        with self.assertRaises(ValueError):
            live.Runner({'endpoint':'https://example.invalid','owner':{'token':'token'},'ca_bundle':False},self.runner.output)
        with self.assertRaises(ValueError):
            live.Runner({'endpoint':'https://example.invalid','owner':{'token':'token'},'ca_bundle':''},self.runner.output)
        with self.assertRaises(ValueError):
            live.Runner({'endpoint':'https://user:secret@example.invalid','owner':{'token':'token'}},self.runner.output)

    def test_templates_and_actual_ids_match_including_oai_and_dashboard_uids(self):
        self.assertEqual('GET /api/v1/database/{id}',live.canonical('get','/api/v1/database/0b22324e-d06c-4876-b182-005c99e2ec41'))
        self.assertEqual('PUT /api/v1/dashboard/{id}/content',live.canonical('put','/api/v1/dashboard/abc123/content'))
        self.assertEqual('GET /api/v1/oai?verb=Identify',live.canonical('get','/api/v1/oai',[('verb','Identify')]))
        self.assertEqual('GET /api/v1/search/{id}/fields',live.canonical('get','/api/v1/search/database/fields'))

    def test_publication_and_external_lookup_require_explicit_flags(self):
        planned={}
        def record(name, action, **kwargs):
            planned[name]=kwargs
        self.runner.identifier_steps(record,lambda *a,**kw:None,'database','query','table','view',False,None,False)
        for name in ('identifier.publishable.create','identifier.publish','oai.GetRecord','identifier.retrieve.external'):
            self.assertTrue(planned[name].get('reason'),name)

    def test_user_profile_does_not_execute_privileged_cases(self):
        self.runner.profile='user'
        self.runner.clients['admin'].password='admin-secret'
        self.runner.step('image.create',lambda:self.fail('admin operation must not run'))
        report=json.loads(self.runner.output.read_text())
        self.assertEqual('not_in_profile',report['cases'][-1]['status'])
        self.assertEqual('not_in_profile',next(e for e in report['endpoint_coverage'] if e['operation']=='POST /api/v1/image')['state'])
        self.assertNotIn('admin-secret',self.runner.output.read_text())
        self.runner.clients['peer'].password=None
        self.runner.step('grant.get',lambda:self.fail('second-account grant probe must not run'))
        self.assertEqual('not_in_profile',self.runner.results[-1]['status'])

    def test_login_parser_keeps_csrf_and_select_defaults_and_rejects_cross_origin(self):
        path=live.HERE/'client-live-login.py'
        spec=importlib.util.spec_from_file_location('live_login',path)
        login=importlib.util.module_from_spec(spec);spec.loader.exec_module(login)
        p=login.Forms();p.feed('<form id="kc-register-form" action="/register"><input type="hidden" name="csrf" value="nonce"><input name="username"><select name="language"><option value="de">German</option><option selected value="en">English</option></select></form>')
        self.assertEqual('nonce',p.forms[0]['fields']['csrf'])
        self.assertEqual('en',p.forms[0]['fields']['language'])
        self.assertFalse(login.same_origin('https://instance.invalid','https://instance.invalid.attacker.invalid/register'))
        self.assertFalse(login.same_origin('https://instance.invalid','http://instance.invalid/register'))
        from types import SimpleNamespace
        config_path=Path(self.directory.name)/'target.json'
        config_path.write_text(json.dumps({'endpoint':'https://first.invalid','owner':{'password':'private-secret'}}))
        with self.assertRaises(ValueError):login.configure(SimpleNamespace(config=config_path,endpoint='https://second.invalid'))
        path=Path(self.directory.name)/'accounts.json'
        login.private_config(path,{'owner':{'password':'private-secret'}},create=True)
        self.assertEqual(0o600,path.stat().st_mode&0o777)
        with self.assertRaises(FileExistsError):login.private_config(path,{},create=True)

    def test_comparison_rejects_different_clients_and_does_not_call_skips_passes(self):
        path=live.HERE/'client-live-compare.py'
        spec=importlib.util.spec_from_file_location('live_compare',path)
        module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
        a={'completed':True,'client_sha256':'same','runner_sha256':'same-runner','profile':'user','cases':[{'case':'operation','status':'passed'},{'case':'optional','status':'skipped'}]}
        b={'completed':True,'client_sha256':'same','runner_sha256':'same-runner','profile':'user','cases':[{'case':'operation','status':'failed','error':'AssertionError'},{'case':'optional','status':'passed'}]}
        result=module.compare(a,b)
        self.assertEqual('candidate_only_failure',result['cases'][0 if result['cases'][0]['case']=='operation' else 1]['state'])
        self.assertEqual(1,result['summary']['uncompared'])
        b['client_sha256']='different'
        self.assertFalse(module.compare(a,b)['comparable_client_and_profile'])
        b['client_sha256']='same';b['completed']=False
        self.assertFalse(module.compare(a,b)['runs_completed'])

    def removal_run(self, contract, *, archived=True, writable=False, listed=False):
        import pandas as pd
        self.runner.table_deletion = contract
        self.runner.resources = {'database':'db', 'table':'table', 'subset':'query', 'identifier':'pid'}
        rows = pd.DataFrame({'id':[1,2], 'value':[10,20]})
        def request(**kw):
            path = kw['url'].split(self.runner.endpoint)[1]
            if kw['method'].lower() == 'delete': return self.response(202)
            if kw['method'].lower() == 'post': return self.response(201 if writable else 403)
            if path == '/api/v1/database/db/table': return self.response(body=[{'id':'table'}] if listed else [])
            if path.startswith('/api/v1/identifier'):
                return self.response(body={'id':'pid','database_id':'db','query_id':'query'})
            if contract == 'physical': return self.response(404)
            return self.response(body={'id':'table','archived_at':'2026-10-03T10:00:00Z' if archived else None})
        self.runner.original_request = request
        def call(method, *a, **kw):
            return rows.copy() if method in ('get_subset_data','get_identifier_data') else None
        with patch.object(requests, 'request', self.runner.transport):
            self.runner.table_deletion_steps(self.runner.step, call, 'db', 'table', 'query')
        return {r['case']:r['status'] for r in self.runner.results}

    def test_physical_removal_requires_absence_from_active_list(self):
        self.assertEqual('passed', self.removal_run('physical')['table.deleted'])
        self.runner.results = []
        self.assertEqual('failed', self.removal_run('physical', listed=True)['table.deleted'])

    def test_archive_checks_identity_timestamp_read_only_and_history(self):
        outcomes = self.removal_run('archive')
        self.assertTrue(all(status == 'passed' for status in outcomes.values()), outcomes)
        self.assertIn('identifier.archived.data', outcomes)
        self.runner.results = []
        outcomes = self.removal_run('archive', archived=False, writable=True)
        self.assertEqual('failed', outcomes['table.deleted'])
        self.assertEqual('failed', outcomes['table.archive.write.denied'])
        self.assertEqual('skipped', outcomes['table.archive.timestamp'])

    def test_comparison_reports_explicit_deletion_contract_difference(self):
        spec = importlib.util.spec_from_file_location('compare_contract', live.HERE/'client-live-compare.py')
        module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
        a = {'completed':True,'client_sha256':'same','runner_sha256':'same-runner','profile':'user',
             'contracts':{'table_deletion':'physical'},'cases':[{'case':'table.deleted','status':'passed'}]}
        b = {**a, 'contracts':{'table_deletion':'archive'}}
        result = module.compare(a,b)
        self.assertFalse(result['contracts_match'])
        self.assertEqual('contract_mismatch', result['cases'][0]['state'])

    def test_public_schema_analysis_counts_as_passed_endpoint_coverage(self):
        path='/api/v1/image/2360f3c4-85e0-4fac-a7c6-73b296b9dde2/analyse/schema/synthetic.csv'
        operation='GET /api/v1/image/{id}/analyse/schema/{id}'
        self.runner.original_request=lambda **kwargs:self.response(200, {'columns':[]})
        with patch.object(requests,'request',self.runner.transport):
            self.runner.step('analysis.analyse_schema',lambda:self.runner.http('GET',path))
        report=json.loads(self.runner.output.read_text())
        endpoint=next(v for v in report['endpoint_coverage'] if v['operation']==operation)
        self.assertIsNone(endpoint['excluded'])
        self.assertEqual('passed',endpoint['state'])
        self.assertEqual(1,endpoint['attempts'])
        self.assertTrue(next(v for v in report['endpoint_coverage'] if v['operation'].endswith('/data/ingest'))['excluded'])
        self.assertTrue(next(v for v in report['endpoint_coverage'] if v['operation'].endswith('/synchronize'))['excluded'])
        self.assertTrue(next(v for v in report['endpoint_coverage'] if v['operation']=='PUT /api/v1/database/{id}')['excluded'])

    def test_successful_search_requires_the_fixture_in_the_result(self):
        self.runner.resources['database'] = 'fixture-id'
        self.runner.config['search'] = {'token': 'example'}
        def search_cases(name, action, **kwargs):
            if name in ('search.fuzzy', 'search.general'):
                return self.runner.step(name, action, **kwargs)
        for records, expected in [([], 'failed'), ([{'id':'other'}], 'failed'), ([{'id':'fixture-id'}], 'passed')]:
            with self.subTest(records=records), patch.object(self.runner, 'http', return_value=self.response(200, records)):
                self.runner.results = []
                self.runner.search_steps(search_cases, '/api/v1/database/fixture-id')
                self.assertEqual([expected, expected], [result['status'] for result in self.runner.results])

    def test_replication_sdk_reads_and_empty_retry_use_fixture_ids(self):
        from types import SimpleNamespace
        self.runner.clients['system'].password = 'system-test'
        self.runner.resources['database'] = 'new-database'
        self.runner.replication_ids = {'local_database':'local-db', 'peer_database':'peer-db',
            'local_table':'local-table', 'peer_table':'peer-table', 'receiver':True}
        healthy = SimpleNamespace(health=SimpleNamespace(status='UP'), outbox=SimpleNamespace(total=0))
        def sdk(method, *args, role):
            self.assertEqual('system', role)
            if method == 'get_replication_status': return healthy
            if method in ('get_metadata_replication_outbox', 'get_replication_outbox'): return []
            if method == 'get_replication_transports':
                return live.dto.ReplicationTransports(routes=[], sites=[], rabbitmq_sites=[])
            if method == 'get_replication_access':
                return [SimpleNamespace(database_id='local-db', status='MAPPED')]
            if method == 'get_pending_replication_access': return []
            if method == 'get_replication_journal':
                self.assertEqual(('local-db', 0, None, 1), args)
                return live.dto.ReplicationJournal(through=0, legacy_through=0, next_after=0, events=[])
            if method in ('get_data_replication_outbox', 'retry_data_replication_outbox'):
                self.assertEqual(('new-database',), args)
                return [] if method.startswith('get_') else 0
            if method == 'find_local_database_id_by_replica_database_id':
                self.assertEqual(('peer-db',), args)
                return SimpleNamespace(local_database_id='local-db', replica_database_id='peer-db')
            self.assertEqual(('local-db', 'peer-table'), args)
            return SimpleNamespace(local_table_id='local-table', replica_table_id='peer-table')
        def raw(method, path, **kwargs):
            self.assertEqual('GET', method)
            self.assertIn('/local-db/table/local-table/', path)
            return self.response(body={'tuples':[]})
        with patch.object(self.runner, 'sdk', side_effect=sdk), patch.object(self.runner, 'http', side_effect=raw):
            self.runner.replication_reads(self.runner.step)
        self.assertEqual(12, len(self.runner.results))
        self.assertTrue(all(row['status'] == 'passed' for row in self.runner.results), self.runner.results)

    def test_retry_never_targets_a_nonempty_fixture_outbox(self):
        from types import SimpleNamespace
        self.runner.clients['system'].password = 'system-test'
        self.runner.resources['database'] = 'new-database'
        calls = []
        def sdk(method, *args, **kwargs):
            calls.append(method)
            if method == 'get_replication_status':
                return SimpleNamespace(health=SimpleNamespace(status='UP'), outbox=SimpleNamespace(total=0))
            return [SimpleNamespace(database_id='new-database', attempts=1)]
        with patch.object(self.runner, 'sdk', side_effect=sdk):
            self.runner.replication_reads(self.runner.step)
        self.assertNotIn('retry_data_replication_outbox', calls)
        self.assertEqual('skipped', next(c['status'] for c in self.runner.results if 'retry_empty' in c['case']))

    def test_inventory_matches_current_source(self):
        root=Path(__file__).resolve().parents[1]
        self.assertEqual(json.loads((live.HERE/'client-live-endpoints.json').read_text()),live.source_inventory(root))


class BearerSessionTest(unittest.TestCase):
    def setUp(self):
        self.session = live.BearerSession('https://example.invalid', 'owner', 'password', {'client_id': 'test'})

    def response(self, token='access', refresh='refresh'):
        return io.BytesIO(json.dumps({'access_token': token, 'refresh_token': refresh, 'expires_in': 60}).encode())

    def test_concurrent_requests_share_one_login_and_refresh_before_expiry(self):
        from concurrent.futures import ThreadPoolExecutor
        from urllib.parse import parse_qs
        with patch.object(self.session.http, 'open', side_effect=lambda *a, **k: self.response()) as login:
            with ThreadPoolExecutor(max_workers=4) as pool:
                self.assertEqual(['access'] * 12, list(pool.map(lambda _: self.session.token(), range(12))))
            self.assertEqual(1, login.call_count)
            self.session.expires_at = 0
            self.session.token()
            self.assertEqual(2, login.call_count)
            request = login.call_args.args[0]
            body = parse_qs(request.data.decode())
            self.assertEqual(['refresh_token'], body['grant_type'])
            self.assertNotIn('password', body)
            self.assertEqual('https://example.invalid/realms/dbrepo/protocol/openid-connect/token', request.full_url)

    def test_failed_login_is_not_retried_or_exposed(self):
        with patch.object(self.session.http, 'open', side_effect=OSError('secret-response')) as login:
            for _ in range(2):
                with self.assertRaisesRegex(RuntimeError, '^Bearer authentication failed') as error:
                    self.session.token()
                self.assertNotIn('secret-response', str(error.exception))
            self.assertEqual(1, login.call_count)

    def test_runner_uses_bearer_only_for_configured_human_accounts(self):
        with tempfile.TemporaryDirectory() as directory:
            runner = live.Runner({'endpoint': 'https://example.invalid', 'oidc': {'client_id': 'test'},
                'owner': {'username': 'owner', 'password': 'password'},
                'system': {'username': 'system', 'password': 'system-password'}}, Path(directory) / 'report.json')
            session = runner.bearer_sessions[('owner', 'password')]
            response = requests.Response(); response.status_code = 200
            with patch.object(session, 'token', return_value='bearer-secret'), patch.object(runner, 'original_request', return_value=response) as request:
                runner.transport(method='get', url=runner.endpoint + '/api/v1/database', auth=('owner', 'password'))
                self.assertIsNone(request.call_args.kwargs['auth'])
                self.assertEqual('Bearer bearer-secret', request.call_args.kwargs['headers']['Authorization'])
                runner.transport(method='get', url=runner.endpoint + '/api/v1/database', auth=('system', 'system-password'))
                self.assertEqual(('system', 'system-password'), request.call_args.kwargs['auth'])
                self.assertNotIn('bearer-secret', json.dumps(runner.http_calls))


class ReleaseEvidenceTest(unittest.TestCase):
    def setUp(self):
        from client_live_evidence import CORE_COMPONENTS, toolchain
        self.commit = 'a' * 40
        self.catalog = json.loads((live.HERE / 'client-live-endpoints.json').read_text())
        cases = ['search.fuzzy', 'identifier.retrieve.external', 'identifier.publish', 'oai.GetRecord']
        endpoint = 'https://candidate.invalid'
        self.report = {'completed': True, 'profile': 'full', 'endpoint': endpoint, 'run_id': 'candidate-run',
            'cases': [{'case': name, 'status': 'passed'} for name in cases],
            'endpoint_coverage': [{**e, 'state': 'excluded' if e['excluded'] else 'passed', 'passed_cases': 1}
                                  for e in self.catalog['endpoints']],
            'client_methods': {name: 'attempted' for name in self.catalog['client_methods']},
            'toolchain': toolchain(live.HERE, Path(live.importlib.import_module('dbrepo').__file__).parent),
            'runtime_versions': {'python': '3.11'},
            'deployment': {'endpoint': endpoint, 'commit': self.commit, 'images': {name: 'sha256:' + 'b' * 64 for name in CORE_COMPONENTS}}}

        self.baseline_commit = 'c' * 40
        self.baseline = dict(self.report, run_id='baseline-run',
                             deployment=dict(self.report['deployment'], commit=self.baseline_commit))

    def test_release_requires_independent_runs_and_an_identified_baseline(self):
        from client_live_evidence import release_check
        for run_id in (None, self.baseline['run_id']):
            candidate = dict(self.report, run_id=run_id)
            result = release_check(self.baseline, candidate, self.commit, self.baseline_commit)
            self.assertEqual('incomplete', result['state'])
            self.assertTrue(any('independent run IDs' in gap for gap in result['evidence_gaps']))
        result = release_check(self.baseline, self.report, self.commit, 'd' * 40)
        self.assertEqual('incomplete', result['state'])
        self.assertTrue(any('deployed baseline' in gap for gap in result['evidence_gaps']))
        with self.assertRaisesRegex(ValueError, 'full baseline commit'):
            release_check(self.baseline, self.report, self.commit, 'main')

    def test_release_comparison_distinguishes_failed_skipped_and_missing_cases(self):
        from copy import deepcopy
        from client_live_evidence import release_check
        self.assertEqual('passed', release_check(self.baseline, self.report, self.commit, self.baseline_commit)['state'])
        for status in ('failed', 'skipped', None):
            candidate = deepcopy(self.report)
            if status:
                candidate['cases'][0]['status'] = status
            else:
                candidate['cases'].pop(0)
            result = release_check(self.baseline, candidate, self.commit, self.baseline_commit)
            self.assertEqual('failed' if status == 'failed' else 'incomplete', result['state'])
            self.assertIn('search.fuzzy', result['previously_passing_unverified'])

    def test_strict_release_rejects_wrong_target_toolchain_or_coverage(self):
        from copy import deepcopy
        from client_live_evidence import release_check
        for key, value in [('deployment', None), ('toolchain', {}), ('cases', []), ('profile', 'user'),
                           ('completed', False), ('endpoint_coverage', []), ('client_methods', {}),
                           ('runtime_versions', {})]:
            with self.subTest(key=key):
                candidate = dict(self.report, **{key: value})
                self.assertEqual('incomplete', release_check(self.baseline, candidate, self.commit, self.baseline_commit)['state'])
        candidate = deepcopy(self.report)
        candidate['deployment']['images'] = {'ui': 'sha256:' + 'b' * 64}
        self.assertEqual('incomplete', release_check(self.baseline, candidate, self.commit, self.baseline_commit)['state'])
        candidate = deepcopy(self.report)
        operation = next(entry for entry in candidate['endpoint_coverage'] if not entry['excluded'])
        operation.update(state='attempted', passed_cases=0)
        result = release_check(self.baseline, candidate, 'c' * 40, self.baseline_commit)
        self.assertEqual('incomplete', result['state'])
        self.assertIn(operation['operation'], result['uncovered_operations'])
        self.assertTrue(any('deployed candidate' in reason for reason in result['evidence_gaps']))

    def test_deployment_digests_are_bound_to_endpoint(self):
        from client_live_evidence import deployment
        manifest = self.report['deployment']
        entry = dict(manifest, images={'data': 'example.invalid/data@sha256:' + '3' * 64})
        self.assertEqual({'data': 'sha256:' + '3' * 64}, deployment(entry, self.report['endpoint'])['images'])
        for bad in ({**manifest, 'images': {'data': 'image:latest'}}, {**manifest, 'endpoint': None},
                    {**manifest, 'endpoint': 'https://another.invalid'}):
            with self.assertRaises(ValueError):
                deployment(bad, self.report['endpoint'])

    def test_companion_evidence_requires_matching_site_build_and_runner(self):
        from uuid import uuid4
        from client_live_evidence import replication_fixture, replication_sources
        endpoint = self.report['endpoint']
        sites = {'origin': 'https://origin.invalid', 'target': endpoint, 'third': 'https://third.invalid'}
        run = 'replication_acceptance_' + '1' * 16
        resources = [{'site': site, 'kind': kind, 'id': str(uuid4()), 'name': run if kind == 'database' else 'roundtrip',
                      'internal_name': 'db' if kind == 'database' else 'roundtrip'}
                     for kind in ('database', 'table') for site in sites]
        op = 'GET /api/replication/status'
        companion = {'status':'PASS', 'protocol':'master-timestamp-history-v3', 'run':run,
                     'checks':[{'name':'fixture_setup','status':'PASS'}], 'sites':sites, 'resources':resources,
                     'deployments':{'target':self.report['deployment']}, 'suite_sha256':replication_sources(live.HERE),
                     'http_operations':{'target':{op:{'200':3,'500':2}}, 'origin':{op:{'200':50}}}}
        ids, proof = replication_fixture(companion, endpoint, self.report['deployment'], live.HERE)
        self.assertEqual(resources[1]['id'], ids['local_database'])
        self.assertEqual(resources[0]['id'], ids['peer_database'])
        self.assertEqual({op:3}, proof['http_successes'])
        for key in ('deployments', 'suite_sha256'):
            old = {k:v for k,v in companion.items() if k != key}
            _, historical = replication_fixture(old, endpoint, self.report['deployment'], live.HERE)
            self.assertFalse(historical['eligible'])
            self.assertEqual({}, historical['http_successes'])
        with self.assertRaises(ValueError):
            replication_fixture(dict(companion,status='FAIL'), endpoint, self.report['deployment'], live.HERE)

if __name__=='__main__':
    unittest.main()
