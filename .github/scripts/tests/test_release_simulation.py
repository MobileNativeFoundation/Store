from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import unittest
import urllib.parse
import zipfile

ROOT = Path(__file__).resolve().parents[3]
SPEC = importlib.util.spec_from_file_location('release_control', ROOT / '.github/scripts/release_control.py')
CONTROL = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CONTROL)
# Read from the manifest so a roster change is a one-file edit rather than a count to chase
# through these fixtures.
# The independent check that this roster matches the BOM and STABILITY.md lives in
# test_workflow_contract.py's test_publication_roster_matches_bom_and_root_version.
ARTIFACTS = json.loads((ROOT / '.github/release-manifest.json').read_text())['artifacts']


GROUP = 'org.mobilenativefoundation.store'


class StubCentral(ThreadingHTTPServer):
    """A Central Portal that records every request and holds one deployment in memory."""

    def __init__(self):
        super().__init__(('127.0.0.1', 0), StubCentralHandler)
        self.url = f'http://127.0.0.1:{self.server_port}'
        self.calls = []
        self.bundle = None
        self.name = None
        self.states = ['PENDING', 'VALIDATING', 'VALIDATED']
        self.after_publish = ['PUBLISHING', 'PUBLISHED']
        self.fail = {}
        # The answer to an operation that Central has carried out. None closes the connection.
        self.lose = {}
        self.dropped = False
        self.drop_purl = False

    def operations(self):
        return [call for call in self.calls if call != 'status']


class StubCentralHandler(BaseHTTPRequestHandler):
    def log_message(self, *arguments):
        pass

    def answer(self, code, body=''):
        if code is None:
            return
        self.send_response(code)
        self.end_headers()
        self.wfile.write(body.encode())

    def handle_operation(self):
        central = self.server
        url = urllib.parse.urlsplit(self.path)
        query = dict(urllib.parse.parse_qsl(url.query))
        body = self.rfile.read(int(self.headers.get('Content-Length') or 0))
        operation = {('POST', 'upload'): 'upload', ('POST', 'status'): 'status',
                     ('POST', 'deployment-1'): 'publish', ('DELETE', 'deployment-1'): 'drop'}[
                         (self.command, url.path.removeprefix('/api/v1/publisher/').split('/')[-1])]
        central.calls.append(operation)
        # base64 of user:secret
        if self.headers['Authorization'] != 'Bearer dXNlcjpzZWNyZXQ=':
            return self.answer(401)
        if central.fail.get(operation):
            code = central.fail[operation].pop(0)
            if code < 0:
                # Promise more bytes than the answer has.
                self.send_response(-code)
                self.send_header('Content-Length', '100')
                self.end_headers()
                return self.wfile.write(b'{')
            return self.answer(code, 'stub failure')
        if operation == 'upload':
            central.publishing_type = query['publishingType']
            central.name = query['name']
            boundary = self.headers['Content-Type'].split('boundary=')[1].encode()
            content = body.split(b'\r\n\r\n', 1)[1].removesuffix(b'\r\n--' + boundary + b'--\r\n')
            central.bundle = zipfile.ZipFile(io.BytesIO(content))
            return self.answer(201, 'deployment-1')
        if operation == 'publish':
            central.states = list(central.after_publish)
            return self.answer(central.lose.get('publish', 204))
        if operation == 'drop':
            code = 404 if central.dropped else central.lose.get('drop', 204)
            central.dropped = True
            return self.answer(code)
        state = central.states.pop(0) if len(central.states) > 1 else central.states[0]
        status = dict(deploymentId='deployment-1', deploymentState=state)
        if state == 'FAILED':
            status['errors'] = {'pkg:maven/example': ['Invalid signature']}
        elif central.bundle:
            poms = [name for name in central.bundle.namelist() if name.endswith('.pom')]
            status['purls'] = [f'pkg:maven/{GROUP}/{pom.split("/")[-3]}@{pom.split("/")[-2]}' for pom in poms]
            if central.drop_purl:
                status['purls'].pop()
        self.answer(200, json.dumps(status))

    do_POST = do_DELETE = handle_operation


class ReleaseSimulation(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        (self.root / '.github/scripts').mkdir(parents=True)
        shutil.copy(ROOT / '.github/scripts/release_control.py', self.root / '.github/scripts')
        shutil.copy(ROOT / '.github/release-manifest.json', self.root / '.github')
        (self.root / 'gradle.properties').write_text(f'GROUP={GROUP}\nVERSION_NAME=6.0.0-alpha01\n')
        (self.root / 'CHANGELOG.md').write_text('## [6.0.0-alpha01] (2026-09-06)\n\nRelease changes.\n')
        binaries = self.root / 'bin'
        binaries.mkdir()
        self.env = dict(os.environ, PATH=str(binaries) + os.pathsep + os.environ['PATH'],
                        GITHUB_REPOSITORY='MobileNativeFoundation/Store', GITHUB_EVENT_NAME='push',
                        GITHUB_REF='refs/tags/v6.0.0-alpha01', GITHUB_SHA='a' * 40,
                        GITHUB_RUN_ID='123', GITHUB_RUN_ATTEMPT='1', STUB_DIRECTORY=str(self.root))
        needs = {name: {'result': 'success', 'outputs': dict(source_sha='a' * 40, run_id='123',
                                                          run_attempt='1', version='6.0.0-alpha01')} for name in
                 json.loads((ROOT / '.github/release-manifest.json').read_text())['release_jobs']}
        for name in ['release-matrix', 'release-full-suite']:
            needs[name]['outputs'] = dict(source_sha='a' * 40, run_id='123', run_attempt='1', version='6.0.0-alpha01')
        self.env['VALIDATION_NEEDS'] = json.dumps(needs)
        self.central = StubCentral()
        threading.Thread(target=self.central.serve_forever, daemon=True).start()
        self.addCleanup(self.central.server_close)
        self.addCleanup(self.central.shutdown)
        self.env.update(ORG_GRADLE_PROJECT_mavenCentralUsername='user', ORG_GRADLE_PROJECT_mavenCentralPassword='secret')
        self.executable(binaries / 'git', 'import os\nprint(os.environ["GITHUB_SHA"])\n')
        self.executable(binaries / 'gh', '''import json, os, sys
from pathlib import Path
root = Path(os.environ['STUB_DIRECTORY'])
state = root / 'github-release.json'
operation = sys.argv[2]
if operation == 'view':
    if not state.exists():
        sys.exit(1)
    print(state.read_text())
elif operation == 'create':
    if state.exists():
        sys.exit(1)
    state.write_text(json.dumps(dict(tagName=sys.argv[3], draft=True)))
elif operation == 'upload':
    if os.environ.get('STUB_FAIL_RECORD') == '1':
        sys.exit(1)
    receipt = Path(sys.argv[4])
    (root / 'uploaded-receipt.json').write_text(receipt.read_text())
elif operation == 'edit':
    record = json.loads(state.read_text())
    record['draft'] = False
    state.write_text(json.dumps(record))
else:
    sys.exit(2)
''')
        self.executable(self.root / 'gradlew', '''import json, os, sys
from pathlib import Path
root = Path(os.environ['STUB_DIRECTORY'])
arguments = [argument for argument in sys.argv[1:] if argument != '--stacktrace']
with (root / 'maven-calls.txt').open('a') as calls:
    calls.write(' '.join(arguments) + '\\n')
version = dict(line.split('=') for line in (root / 'gradle.properties').read_text().split())['VERSION_NAME']
for argument in arguments:
    if argument.startswith('-PVERSION_NAME='):
        version = argument.split('=')[1]
group = 'org.mobilenativefoundation.store'
artifacts = json.loads((root / '.github/release-manifest.json').read_text())['artifacts']
for argument in arguments:
    if argument.startswith('-'):
        continue
    _, project, task = argument.split(':')
    if os.environ.get('STUB_FAIL_MODULE') == project:
        sys.exit(1)
    if task != 'publishAllPublicationsToCentralStagingRepository' or os.environ.get('STUB_OMIT_MODULE') == project:
        continue
    if any('mavenCentral' in key for key in os.environ):
        sys.exit('staging must not receive the Central credentials')
    artifact = 'store6-' + project
    target = root / 'build/central-staging' / group.replace('.', '/') / artifact / version
    target.mkdir(parents=True)
    (target.parent / 'maven-metadata.xml').write_text('<metadata/>')
    managed = ''.join(f'<dependency><groupId>{group}</groupId><artifactId>{name}</artifactId>'
                      f'<version>{version}</version></dependency>' for name in artifacts if name != artifact)
    if project != 'bom':
        managed = (f'<dependency><groupId>{group}</groupId><artifactId>store6-bom</artifactId>'
                   f'<version>{version}</version><type>pom</type><scope>import</scope></dependency>')
    files = {'.pom': '<project xmlns="http://maven.apache.org/POM/4.0.0">'
                     f'<groupId>{group}</groupId><artifactId>{artifact}</artifactId><version>{version}</version>'
                     f'<dependencyManagement><dependencies>{managed}</dependencies></dependencyManagement></project>',
             '.module': json.dumps(dict(component=dict(group=group, module=artifact, version=version), variants=[
                 {'name': 'jvm', 'available-at': dict(group=group, module=artifact + '-jvm', version=version)}
                 ] if os.environ.get('STUB_OMIT_TARGET') == project else []))}
    for extension, content in files.items():
        path = target / f'{artifact}-{version}{extension}'
        path.write_text(content)
        for suffix in ['.asc', '.md5', '.sha1', '.sha256', '.sha512', '.asc.md5', '.asc.sha1', '.asc.sha256', '.asc.sha512']:
            if suffix != os.environ.get('STUB_OMIT_SUFFIX'):
                path.with_name(path.name + suffix).write_text('stub')
''')

    def executable(self, path, body):
        path.write_text('#!/usr/bin/env python3\n' + body)
        path.chmod(0o755)

    def run_command(self, command, success=True, arguments=()):
        result = subprocess.run(['python3', '.github/scripts/release_control.py', command,
                                 '--portal-url', self.central.url, '--poll-seconds', '0.01', *arguments],
                                cwd=self.root, env=self.env, text=True, capture_output=True)
        if success:
            self.assertEqual(result.returncode, 0, result.stderr)
        else:
            self.assertNotEqual(result.returncode, 0, result.stdout)
        return result

    def receipt(self, name='publication-receipt.json'):
        return json.loads((self.root / name).read_text())

    def maven_calls(self):
        path = self.root / 'maven-calls.txt'
        return path.read_text().splitlines() if path.exists() else []

    def test_release_uploads_every_module_once_and_publishes_once(self):
        for command in ['gate', 'reserve', 'publish']:
            self.run_command(command)
        self.assertEqual(self.central.operations(), ['upload', 'publish'])
        self.assertEqual(self.central.publishing_type, 'USER_MANAGED')
        self.assertEqual(self.central.name, f'{GROUP}-6.0.0-alpha01')
        self.assertEqual(self.maven_calls(), [' '.join(
            f':{artifact.removeprefix("store6-")}:publishAllPublicationsToCentralStagingRepository'
            for artifact in ARTIFACTS)])
        names = self.central.bundle.namelist()
        self.assertEqual({name.split('/')[3] for name in names}, set(ARTIFACTS))
        self.assertIn('org/mobilenativefoundation/store/store6-core/6.0.0-alpha01/store6-core-6.0.0-alpha01.pom.asc', names)
        self.assertFalse([name for name in names if 'maven-metadata' in name])
        self.assertEqual({name.split('6.0.0-alpha01.')[1] for name in names},
                         {kind + suffix for kind in ['pom', 'module'] for suffix in ['', '.asc', '.md5', '.sha1']})
        receipt = self.receipt()
        self.assertEqual(receipt['publication_status'], 'complete')
        self.assertEqual(receipt['published_modules'], ARTIFACTS)
        self.assertEqual(receipt['publications'], sorted(ARTIFACTS))
        self.assertEqual(receipt['deployment_id'], 'deployment-1')

    def test_complete_publish_then_record_failure_and_idempotent_repair(self):
        for command in ['gate', 'reserve', 'publish']:
            self.run_command(command)
        receipt = (self.root / 'publication-receipt.json').read_bytes()
        calls = list(self.central.calls)
        self.env['STUB_FAIL_RECORD'] = '1'
        self.run_command('record', success=False)
        self.assertEqual((self.root / 'publication-receipt.json').read_bytes(), receipt)
        self.run_command('reserve', success=False)
        self.run_command('publish', success=False)
        self.env.pop('STUB_FAIL_RECORD')
        self.run_command('record')
        self.run_command('record')
        self.assertEqual((self.root / 'uploaded-receipt.json').read_bytes(), receipt)
        self.assertFalse(json.loads((self.root / 'github-release.json').read_text())['draft'])
        self.assertEqual(len(self.maven_calls()), 1)
        self.assertEqual(self.central.calls, calls)

    def test_a_module_that_fails_to_build_stops_the_release_before_any_upload(self):
        for command in ['gate', 'reserve']:
            self.run_command(command)
        self.env['STUB_FAIL_MODULE'] = 'testing'
        self.run_command('publish', success=False)
        self.assertEqual(self.central.calls, [])
        self.assertEqual(self.receipt()['publication_status'], 'staging')
        self.assertEqual(self.receipt()['published_modules'], [])
        self.run_command('record', success=False)
        self.run_command('reconcile', success=False)
        self.run_command('reserve', success=False)

    def test_an_unsigned_bundle_is_never_uploaded(self):
        for suffix in ['.asc', '.md5', '.sha1']:
            with self.subTest(suffix=suffix):
                self.env['STUB_OMIT_SUFFIX'] = suffix
                self.run_command('gate')
                self.assertIn(f'has no {suffix}', self.run_command('publish', success=False).stderr)
                self.assertEqual(self.central.calls, [])
                (self.root / 'publication-receipt.json').unlink()

    def test_an_incomplete_bundle_is_never_uploaded(self):
        for switch, message in [('STUB_OMIT_MODULE', 'omits a module root'),
                                ('STUB_OMIT_TARGET', 'target id outside the inventory')]:
            with self.subTest(switch=switch):
                self.env[switch] = 'file'
                self.run_command('gate')
                self.assertIn(message, self.run_command('publish', success=False).stderr)
                self.assertEqual(self.central.calls, [])
                self.assertEqual(self.receipt()['publication_status'], 'staging')
                (self.root / 'publication-receipt.json').unlink()
                del self.env[switch]

    def test_a_deployment_that_fails_after_the_publish_request_is_not_a_release(self):
        self.central.after_publish = ['PUBLISHING', 'FAILED']
        for command in ['gate', 'reserve']:
            self.run_command(command)
        self.run_command('publish', success=False)
        self.assertEqual(self.central.operations(), ['upload', 'publish'])
        self.assertEqual(self.receipt()['publication_status'], 'releasing')
        for command in ['record', 'reconcile']:
            self.run_command(command, success=False)
        self.assertTrue(json.loads((self.root / 'github-release.json').read_text())['draft'])

    def test_a_rejected_deployment_is_never_published(self):
        self.central.states = ['PENDING', 'FAILED']
        self.run_command('gate')
        self.assertIn('Invalid signature', self.run_command('publish', success=False).stderr)
        self.assertEqual(self.central.operations(), ['upload'])
        self.assertEqual(self.receipt()['publication_status'], 'validating')
        self.run_command('record', success=False)

    def test_a_deployment_that_differs_from_the_bundle_is_never_published(self):
        self.central.drop_purl = True
        self.run_command('gate')
        self.assertIn('does not match the bundle', self.run_command('publish', success=False).stderr)
        self.assertEqual(self.central.operations(), ['upload'])
        self.assertEqual(self.receipt()['publication_status'], 'validated')
        self.central.states = ['PUBLISHED']
        self.assertIn('does not match the bundle', self.run_command('reconcile', success=False).stderr)
        self.assertEqual(self.receipt()['publication_status'], 'validated')

    def test_a_deployment_published_by_someone_else_stops_the_run(self):
        self.central.states = ['PUBLISHING']
        self.run_command('gate')
        self.assertIn('is PUBLISHING; expected VALIDATED', self.run_command('publish', success=False).stderr)
        self.assertEqual(self.central.operations(), ['upload'])

    def test_polling_survives_lost_answers_but_not_a_refusal(self):
        self.central.fail['status'] = [500, 429, 503, -200, -502]
        self.run_command('gate')
        self.run_command('publish')
        self.assertEqual(self.central.operations(), ['upload', 'publish'])
        (self.root / 'publication-receipt.json').unlink()
        self.central.calls.clear()
        self.central.states = ['VALIDATED']
        self.central.fail['status'] = [403]
        self.run_command('publish', success=False)
        self.assertEqual(self.central.calls, ['upload', 'status'])

    def test_a_lost_publish_answer_is_settled_by_the_state_of_the_deployment(self):
        self.central.after_publish = ['VALIDATED', 'PUBLISHING', 'PUBLISHED']
        self.run_command('gate')
        for answer in [502, None]:
            with self.subTest(answer=answer):
                self.central.lose = dict(publish=answer)
                self.central.states = ['VALIDATED']
                self.central.calls.clear()
                self.run_command('publish')
                self.assertEqual(self.central.operations(), ['upload', 'publish'])
                self.assertEqual(self.receipt()['publication_status'], 'complete')
                (self.root / 'publication-receipt.json').unlink()

    def test_a_refused_publish_request_is_reconciled_without_a_second_publish(self):
        for command in ['gate', 'reserve']:
            self.run_command(command)
        self.central.fail['publish'] = [403]
        self.run_command('publish', success=False)
        self.assertEqual(self.receipt()['publication_status'], 'releasing')
        self.assertEqual(self.receipt()['published_modules'], [])
        self.run_command('record', success=False)
        self.central.states = ['PUBLISHING']
        self.assertIn('is PUBLISHING, not PUBLISHED', self.run_command('reconcile', success=False).stderr)
        self.assertEqual(self.receipt()['publication_status'], 'releasing')
        self.central.states = ['PUBLISHED']
        self.run_command('reconcile')
        self.run_command('reconcile')
        self.run_command('record')
        self.assertEqual(self.central.operations(), ['upload', 'publish'])
        self.assertEqual(self.receipt()['published_modules'], ARTIFACTS)
        self.assertFalse(json.loads((self.root / 'github-release.json').read_text())['draft'])

    def trial(self, success=True):
        self.env.update(GITHUB_EVENT_NAME='workflow_dispatch', GITHUB_REF='refs/heads/store6')
        return self.run_command('central-trial', success, ['--receipt', 'central-trial.json'])

    def test_a_trial_validates_an_unused_version_and_drops_it(self):
        for version, trial in [('6.0.0-SNAPSHOT', '6.0.0-trial123.1'), ('6.0.0-alpha01', '6.0.0-alpha01-trial123.1')]:
            with self.subTest(version=version):
                (self.root / 'gradle.properties').write_text(f'GROUP={GROUP}\nVERSION_NAME={version}\n')
                self.central.states = ['PENDING', 'VALIDATING', 'VALIDATED']
                self.central.calls.clear()
                self.trial()
                self.assertEqual(self.central.operations(), ['upload', 'drop'])
                self.assertEqual(self.central.publishing_type, 'USER_MANAGED')
                self.assertEqual({name.split('/')[4] for name in self.central.bundle.namelist()}, {trial})
                self.assertEqual(self.receipt('central-trial.json')['publication_status'], 'dropped')
        self.assertFalse((self.root / 'publication-receipt.json').exists())
        self.assertFalse((self.root / 'github-release.json').exists())

    def test_a_failed_trial_never_publishes(self):
        self.central.drop_purl = True
        self.trial(success=False)
        self.assertEqual(self.central.operations(), ['upload', 'drop'])
        self.central.calls.clear()
        self.central.states = ['FAILED']
        self.trial(success=False)
        self.assertEqual(self.central.operations(), ['upload'])
        self.central.calls.clear()
        self.env['STUB_FAIL_MODULE'] = 'core'
        self.trial(success=False)
        self.assertEqual(self.central.calls, [])

    def test_a_trial_drops_until_central_confirms(self):
        self.central.lose = dict(drop=None)
        self.central.fail['drop'] = [-502, 429]
        self.trial()
        self.assertEqual(self.central.operations(), ['upload', 'drop', 'drop', 'drop', 'drop'])
        self.assertEqual(self.receipt('central-trial.json')['publication_status'], 'dropped')

    def test_a_refused_drop_fails_the_trial_and_hides_no_other_error(self):
        self.central.drop_purl = True
        self.central.fail['drop'] = [403]
        errors = self.trial(success=False).stderr
        self.assertIn('does not match the bundle', errors)
        self.assertIn('Central answered 403 to DELETE deployment/deployment-1', errors)
        self.assertEqual(self.receipt('central-trial.json')['publication_status'], 'validated')

    def test_a_trial_receipt_cannot_complete_a_release(self):
        self.trial()
        self.env.update(GITHUB_EVENT_NAME='push', GITHUB_REF='refs/tags/v6.0.0-alpha01')
        for command in ['record', 'reconcile']:
            self.run_command(command, success=False, arguments=['--receipt', 'central-trial.json'])

    def test_a_trial_does_not_run_for_a_tag_or_in_another_repository(self):
        self.run_command('central-trial', success=False)
        self.env['GITHUB_REPOSITORY'] = 'someone/Store'
        self.trial(success=False)
        self.assertEqual(self.central.calls + self.maven_calls(), [])

    def test_snapshot_dispatch_uses_snapshot_tasks_without_github_release(self):
        (self.root / 'gradle.properties').write_text(f'GROUP={GROUP}\nVERSION_NAME=6.0.0-SNAPSHOT\n')
        self.env.update(GITHUB_EVENT_NAME='workflow_dispatch', GITHUB_REF='refs/heads/store6')
        needs = json.loads(self.env['VALIDATION_NEEDS'])
        for job in needs.values():
            job['outputs']['version'] = '6.0.0-SNAPSHOT'
        self.env['VALIDATION_NEEDS'] = json.dumps(needs)
        for command in ['gate', 'reserve', 'publish', 'record']:
            self.run_command(command)
        self.assertFalse((self.root / 'github-release.json').exists())
        calls = (self.root / 'maven-calls.txt').read_text().splitlines()
        self.assertEqual(len(calls), len(ARTIFACTS))
        self.assertTrue(all(call.endswith(':publishToMavenCentral') for call in calls))
        self.assertEqual(self.central.calls, [])

    def write_execution(self, name, **fields):
        record = dict(schema_version=1, source_sha='a' * 40, checked_out_sha='a' * 40,
                      version='6.0.0-alpha01', repository='MobileNativeFoundation/Store',
                      run_id='123', run_attempt='1', gradle_exit_code=0, classification='passed',
                      task_outcome='executed', log_sha256='0' * 64)
        record.update(fields)
        path = self.root / 'full-suite-artifacts' / name / 'full-suite-evidence' / 'execution.json'
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(record))

    def write_full_suite_executions(self, shards=4):
        lincheck = 'org.mobilenativefoundation.store6.mutations.MutationJournalLincheckTest'
        for package, name in [('example', 'ExampleTest'), (lincheck.rsplit('.', 1)[0], lincheck.rsplit('.', 1)[1])]:
            source = self.root / 'mutations/src/jvmTest/kotlin' / (name + '.kt')
            source.parent.mkdir(parents=True, exist_ok=True)
            source.write_text('package ' + package + '\nclass ' + name + '\n')
        self.write_execution('results-jvmTest', task=':mutations:jvmTest', shard=None,
                             executed_classes=['example.ExampleTest'],
                             test_identifiers=[dict(id='example.ExampleTest#works', outcome='passed')])
        for index in range(1, shards + 1):
            indices = [value for value in range(CONTROL.LINCHECK_SCENARIO_COUNT)
                       if value % shards == index - 1]
            self.write_execution(
                'results-lincheck-' + str(index), task=':mutations:lincheckTest',
                shard=f'{index}/{shards}',
                scenario_indices=indices,
                scenario_digest=CONTROL.LINCHECK_SCENARIO_DIGEST,
                executed_iterations=len(indices),
                executed_classes=[lincheck],
                test_identifiers=[dict(id=lincheck + '#inMemoryJournalTransactions_areLinearizable',
                                       outcome='passed')])
        self.env['FULL_SUITE_EXECUTIONS'] = 'full-suite-artifacts'
        self.env['FULL_SUITE_SHARDS'] = str(shards)

    def test_matrix_and_full_suite_cli_preserve_leaf_attempt_provenance(self):
        manifest = json.loads((self.root / '.github/release-manifest.json').read_text())
        output = self.root / 'job-outputs.txt'
        self.env['GITHUB_OUTPUT'] = str(output)
        self.write_full_suite_executions()
        for command, required in [('matrix', manifest['matrix_jobs']),
                                  ('full-suite', manifest['full_suite_jobs'])]:
            with self.subTest(command=command):
                needs = {name: dict(result='success', outputs=dict(source_sha='a' * 40, run_id='123',
                                                                  run_attempt='1', version='6.0.0-alpha01'))
                         for name in required}
                self.env['VALIDATION_NEEDS'] = json.dumps(needs)
                self.run_command(command)
                record = json.loads((self.root / 'release-evidence.json').read_text())
                self.assertEqual(record['checks'], needs)
                self.assertIn('version=6.0.0-alpha01\n', output.read_text())
                saved_outputs = output.read_bytes()
                for name in required:
                    with self.subTest(job=name):
                        needs[name]['outputs']['run_attempt'] = '0'
                        self.env['VALIDATION_NEEDS'] = json.dumps(needs)
                        self.run_command(command, success=False)
                        self.assertEqual(output.read_bytes(), saved_outputs)
                        needs[name]['outputs']['run_attempt'] = '1'
        self.assertFalse((self.root / 'maven-calls.txt').exists())

    def test_the_full_suite_cli_refuses_an_incomplete_shard_census(self):
        manifest = json.loads((self.root / '.github/release-manifest.json').read_text())
        output = self.root / 'job-outputs.txt'
        self.env['GITHUB_OUTPUT'] = str(output)
        self.write_full_suite_executions()
        self.env['VALIDATION_NEEDS'] = json.dumps({
            name: dict(result='success', outputs=dict(source_sha='a' * 40, run_id='123',
                                                      run_attempt='1', version='6.0.0-alpha01'))
            for name in manifest['full_suite_jobs']})
        record = self.root / 'full-suite-artifacts/results-lincheck-2/full-suite-evidence/execution.json'
        saved = record.read_text()
        record.unlink()
        self.run_command('full-suite', success=False)
        self.assertFalse(output.exists())
        record.write_text(saved)
        for missing in ['FULL_SUITE_EXECUTIONS', 'FULL_SUITE_SHARDS']:
            with self.subTest(missing=missing):
                value = self.env.pop(missing)
                self.run_command('full-suite', success=False)
                self.assertFalse(output.exists())
                self.env[missing] = value
        self.run_command('full-suite')
        self.assertIn('version=6.0.0-alpha01\n', output.read_text())


if __name__ == '__main__':
    unittest.main()
