import json
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[3]


class WorkflowContract(unittest.TestCase):
    def setUp(self):
        self.manifest = json.loads((ROOT / '.github/release-manifest.json').read_text())
        self.ci = (ROOT / '.github/workflows/ci.yml').read_text()
        self.matrix = (ROOT / '.github/workflows/store6.yml').read_text()
        self.full = (ROOT / '.github/workflows/store6-full-jvm.yml').read_text()

    def test_complete_reusable_matrix_has_no_missing_job(self):
        self.assertIn('workflow_call:', self.matrix)
        jobs = set(re.findall(r'^  ([\w-]+):\n(?=    (?:if:|runs-on:))', self.matrix, re.MULTILINE))
        self.assertEqual(jobs - {'docs-sync-guard', 'validation-evidence'}, set(self.manifest['matrix_jobs']))
        receipt = self.matrix.split('  validation-evidence:', 1)[1]
        needs = re.search(r'needs: \[(.*?)\]', receipt)[1].split(', ')
        self.assertEqual(set(needs), set(self.manifest['matrix_jobs']))

    def test_publication_waits_for_same_run_validation(self):
        publish = self.ci.split('  publish:', 1)[1]
        needs = re.search(r'needs: \[(.*?)\]', publish)
        self.assertIsNotNone(needs, 'Publication must list every required validation prerequisite')
        self.assertEqual(set(needs[1].split(', ')), set(self.manifest['release_jobs']))
        self.assertIn('uses: ./.github/workflows/store6.yml', self.ci)
        self.assertIn('uses: ./.github/workflows/store6-full-jvm.yml', self.ci)
        self.assertLess(publish.index('release_control.py gate'), publish.index('release_control.py reserve'))
        self.assertLess(publish.index('release_control.py reserve'), publish.index('release_control.py publish'))
        self.assertLess(publish.index('release_control.py publish'), publish.index('publication-receipt-${{'))
        self.assertLess(publish.index('publication-receipt-${{'), publish.index('release_control.py record'))

    def test_the_full_suite_is_one_forced_execution_split_into_shards(self):
        self.assertIn('workflow_call:', self.full)
        self.assertNotIn('sequence', self.full)
        self.assertNotIn('first-execution', self.full)
        self.assertNotIn('second-execution', self.full)
        self.assertIn('shard: [1, 2, 3, 4]', self.full)
        self.assertIn('configuration cache', (ROOT / 'mutations/build.gradle.kts').read_text())
        self.assertIn('fail-fast: false', self.full)
        self.assertIn('shard: ${{ matrix.shard }}/4', self.full)
        self.assertEqual(self.full.count('uses: ./.github/workflows/store6-full-jvm-run.yml'), 2)
        for name, timeout in [('full-mutations-jvm', 'timeout_minutes: 60'),
                              ('lincheck', 'timeout_minutes: 150'),
                              ('validation-evidence', 'timeout-minutes: 10')]:
            with self.subTest(job=name):
                self.assertIn(f'  {name}:\n', self.full)
                self.assertIn(timeout, self.full)
        self.assertIn('lincheck_runner', self.full)
        self.assertIn('macos-latest', self.full)
        self.assertIn("runner: ${{ inputs.lincheck_runner || 'ubuntu-latest' }}", self.full)
        config = (ROOT / 'mutations/build.gradle.kts').read_text()
        self.assertIn('outputs.upToDateWhen { false }', config)
        self.assertIn('outputs.doNotCacheIf(', config)
        self.assertNotIn('lincheck.instrumentAllClasses', config)
        self.assertNotIn('forkEvery', config)
        runner = ROOT / '.github/workflows/store6-full-jvm-run.yml'
        self.assertTrue(runner.exists(), 'Full-suite execution workflow must exist')
        run = runner.read_text()
        self.assertIn('--console=plain', run)
        self.assertIn('release_control.py full-suite-execution', run)
        self.assertIn('case "${LANE_TASK}" in', run)
        self.assertIn('jvmTest|lincheckTest', run)
        self.assertIn('./gradlew ":mutations:${LANE_TASK}"', run)
        self.assertIn('arguments="-Pstore6.lincheckShard=${LANE_SHARD}"', run)
        self.assertIn("arguments='-Pstore6.fullJvmSuite'", run)
        self.assertIn('runs-on: ${{ inputs.runner }}', run)
        self.assertIn('timeout-minutes: ${{ inputs.timeout_minutes }}', run)
        self.assertIn('if: ${{ always() }}', run)
        self.assertNotIn('docs/v6', run + self.full)
        self.assertNotIn('gh issue', run + self.full)

    def test_the_lincheck_scenario_count_matches_the_kotlin_plan(self):
        control = (ROOT / '.github/scripts/release_control.py').read_text()
        plan = (ROOT / 'mutations/src/jvmTest/kotlin/org/mobilenativefoundation/store6/mutations'
                       '/LincheckScenarioPlan.kt').read_text()
        self.assertEqual(re.search(r'(?m)^LINCHECK_SCENARIO_COUNT = (\d+)$', control)[1],
                         re.search(r'(?m)^ *const val SCENARIO_COUNT: Int = (\d+)$', plan)[1])
        self.assertEqual(re.search(r"(?m)^LINCHECK_SCENARIO_DIGEST = '([0-9a-f]+)'$", control)[1],
                         re.search(r'(?m)^ *const val SCENARIO_DIGEST: String = "([0-9a-f]+)"$', plan)[1])
        self.assertIn(r' digest=([0-9a-f]+)', control)
        self.assertIn(r'= Iteration (\d+) / (\d+) =', control)
        self.assertIn('LoggingLevel.INFO', (ROOT / 'mutations/src/jvmTest/kotlin/org/mobilenativefoundation'
                                                   '/store6/mutations/MutationJournalLincheckTest.kt').read_text())
        self.assertIn('CURATED_SCENARIO_INDEX', plan)
        self.assertIn('must never be regenerated', plan)
        self.assertEqual(re.search(r"(?m)^SCENARIO_MARKER = '([^']+)'$", control)[1],
                         re.search(r'SCENARIO_MARKER: String = "([^"]+)"', plan)[1])
        self.assertEqual(re.search(r"(?m)^LINCHECK_CLASS = '([^']+)'$", control)[1].rsplit('.', 1)[1],
                         'MutationJournalLincheckTest')

    def test_publication_roster_matches_bom_and_root_version(self):
        bom = (ROOT / 'bom/build.gradle.kts').read_text()
        constraints = re.findall(r'api\("\$group:([^:]+):\$version"\)', bom)
        self.assertEqual(set(constraints), set(self.manifest['artifacts']) - {self.manifest['artifact_prefix'] + 'bom'})
        self.assertNotIn('version="6.0.0-SNAPSHOT"', self.matrix)
        self.assertIn('release_control.py version', self.matrix)
        self.assertIn('release_control.py publication-versions', self.matrix)
        # A row with a bare release label ships. A row marked "(target)" does not.
        shipping = re.findall(r'^\| `([^`]+)` \|.*\| alpha\d+ \|$',
                              (ROOT / 'STABILITY.md').read_text(), re.MULTILINE)
        # The Swift package is not a Maven artifact.
        self.assertEqual(sorted(name for name in shipping if name != 'store6-swift'), sorted(self.manifest['artifacts']))

    def test_every_published_module_uses_the_prefixed_artifact_id(self):
        prefix = self.manifest['artifact_prefix']
        self.assertEqual(prefix, 'store6-')
        published = {}
        for properties in ROOT.glob('*/gradle.properties'):
            match = re.search(r'(?m)^POM_ARTIFACT_ID=(.+)$', properties.read_text())
            if match:
                published[properties.parent.name] = match[1].strip()
        self.assertTrue(set(self.manifest['artifacts']) <= set(published.values()))
        for project, artifact in published.items():
            with self.subTest(project=project):
                # Gradle project paths stay unprefixed; only the published artifact id carries the prefix.
                self.assertEqual(artifact, prefix + project)
        matrix_modules = re.search(r'(?m)^ +modules=\(([^)]*)\)$', self.matrix)[1].split()
        self.assertEqual(set(matrix_modules), set(published))
        self.assertIn('artifact_id="${artifact_prefix}${module}${suffix}"', self.matrix)
        self.assertIn('--modules "${modules[@]/#/${artifact_prefix}}"', self.matrix)

    def test_record_repair_cannot_invoke_maven(self):
        path = ROOT / '.github/workflows/store6-release-record.yml'
        self.assertTrue(path.exists(), 'An independent record-repair workflow must exist')
        repair = path.read_text()
        self.assertIn('release_control.py record', repair)
        self.assertIn('actions/download-artifact@v4', repair)
        self.assertNotIn('./gradlew', repair)
        self.assertNotIn('release_control.py publish', repair)

    def test_record_repair_dry_run_cannot_change_the_release(self):
        repair = (ROOT / '.github/workflows/store6-release-record.yml').read_text()
        steps = [step for step in repair.split('\n      - ') if 'release_control.py record' in step]
        self.assertEqual(len(steps), 2)
        dry_run, real = steps
        self.assertIn('if: ${{ inputs.dry_run }}', dry_run)
        self.assertIn('PATH="${stub}:${PATH}" python3', dry_run)
        self.assertNotIn('GH_TOKEN', dry_run)
        self.assertIn('if: ${{ !inputs.dry_run }}', real)

    def test_record_repair_can_only_read_from_central(self):
        repair = (ROOT / '.github/workflows/store6-release-record.yml').read_text()
        self.assertEqual(set(re.findall(r'release_control\.py ([\w-]+)', repair)), {'version', 'reconcile', 'record'})
        # The script comes from the release tag, and v6.0.0-alpha01 has no reconcile command.
        self.assertRegex(repair, r'"\$\(jq -r \.publication_status [^\n]*!= complete \]\]; then\n +python3 [^\n]* reconcile ')

    def test_the_central_trial_runs_alone_and_only_on_request(self):
        jobs = {block.split(':', 1)[0]: block for block in re.split(r'\n  (?=[\w-]+:\n)', self.ci.split('\njobs:', 1)[1])}
        trial = jobs.pop('central-trial')
        self.assertIn("github.event_name == 'workflow_dispatch' && inputs.central_trial", trial)
        self.assertEqual(re.findall(r'release_control\.py ([\w-]+)', trial), ['central-trial'])
        self.assertNotIn('contents: write', trial)
        jobs.pop('workflow-fixtures')
        self.assertIn("github.event_name == 'push'", jobs.pop('publish-swift-package').split('\n    runs-on:')[0])
        self.assertEqual({name for name in jobs if name}, {'build-and-test', 'release-matrix', 'release-full-suite', 'publish'})
        for name, block in jobs.items():
            if name:
                with self.subTest(job=name):
                    self.assertIn('!inputs.central_trial', re.split(r'\n    (?:runs-on|uses):', block)[0])
        self.assertIn('        default: false', self.ci.split('central_trial:', 1)[1].split('\npermissions:', 1)[0])

    def test_the_swift_package_contains_the_framework_that_the_matrix_tested(self):
        job = self.ci.split('\n  publish-swift-package:\n', 1)[1].split('\n  central-trial:\n', 1)[0]
        self.assertIn('needs: publish\n', job)
        self.assertIn("needs.publish.result != 'skipped'", job)
        self.assertEqual(re.findall(r'swift_package\.py (.*)', job), ['publish'])
        facade = self.matrix.split('\n  swift-facade:\n', 1)[1].split('\n  klib-publication-check:\n', 1)[0]
        framework = 'store6-swift/build/XCFrameworks/release/Store6Kotlin.xcframework.zip'
        self.assertIn(f'swift_package.py check {framework}\n', facade)
        self.assertRegex(facade, r'name: store6-swift-framework-.*\n +path: ' + re.escape(framework))

    def test_no_gradle_configuration_releases_a_deployment(self):
        scripts = [*ROOT.glob('*.gradle.kts'), *ROOT.glob('*/build.gradle.kts'), *(ROOT / 'tooling/plugins/src/main').rglob('*.kt')]
        self.assertGreater(len(scripts), 20)
        for path in scripts:
            with self.subTest(path=path.relative_to(ROOT)):
                self.assertNotRegex(path.read_text(), r'automaticRelease|publishToMavenCentral\([^)]')
        self.assertIn('name = "centralStaging"', (ROOT / 'build.gradle.kts').read_text())

    def test_every_validation_leaf_emits_checked_source_provenance(self):
        for workflow, names in [(self.ci, ['build-and-test', 'workflow-fixtures']),
                                (self.matrix, self.manifest['matrix_jobs'])]:
            for name in names:
                with self.subTest(job=name):
                    block = re.split(r'\n  (?=\S)', workflow.split(f'  {name}:\n', 1)[1], maxsplit=1)[0]
                    for field in ['source_sha', 'run_id', 'run_attempt', 'version']:
                        self.assertIn(f'{field}: ${{{{ steps.provenance.outputs.{field} }}}}', block)
                    self.assertIn('release_control.py provenance', block)

    def test_full_suite_validation_aggregates_every_execution(self):
        self.assertEqual(self.manifest.get('full_suite_jobs'), ['full-mutations-jvm', 'lincheck'])
        self.assertIn('needs: [' + ', '.join(self.manifest['full_suite_jobs']) + ']', self.full)
        self.assertIn('release_control.py full-suite --output full-suite-validation.json', self.full)
        self.assertIn('actions/download-artifact@v4', self.full)
        self.assertIn('FULL_SUITE_EXECUTIONS:', self.full)
        self.assertIn("FULL_SUITE_SHARDS: '4'", self.full)
        for field in ['source_sha', 'run_id', 'run_attempt', 'version']:
            self.assertIn(f'value: ${{{{ jobs.validation-evidence.outputs.{field} }}}}', self.full)

    def test_publication_verification_passes_each_expected_target(self):
        self.assertIn('publications+=("${artifact_id}")', self.matrix)
        self.assertIn('--publications "${publications[@]}"', self.matrix)


if __name__ == '__main__':
    unittest.main()
