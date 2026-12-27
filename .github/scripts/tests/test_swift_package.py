import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
README = (ROOT / 'store6-swift/README.md').read_text()
MATRIX = (ROOT / '.github/workflows/store6.yml').read_text()
REMOTE = 'https://github.com/MobileNativeFoundation/Store.git'
SOURCES = ['LICENSE', '.github', 'store6-swift']
AUTHOR = ['-c', 'user.name=Test', '-c', 'user.email=test@example.com']


def git(repository, *arguments):
    return subprocess.run(['git', '-C', str(repository), *arguments],
                          check=True, text=True, capture_output=True).stdout.strip()


class SwiftPackage(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.checkout = self.directory / 'checkout'
        for name in git(ROOT, 'ls-files', *SOURCES).splitlines():
            target = self.checkout / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(ROOT / name, target)
        (self.checkout / 'gradle.properties').write_text('VERSION_NAME=6.0.0-alpha04\n')
        git(self.checkout, 'init', '--quiet')
        self.commit('Release')
        git(self.checkout, 'update-ref', 'refs/tags/v6.0.0-alpha04', 'HEAD')
        self.receipt = self.directory / 'publication-receipt.json'
        self.receipt.write_text(json.dumps(dict(publication_status='complete', run_id='42', run_attempt='2',
                                                source_sha=git(self.checkout, 'rev-parse', 'HEAD'))))
        self.framework = self.directory / 'Store6Kotlin.xcframework.zip'
        self.framework.write_bytes(b'framework')
        self.remote = self.directory / 'remote'
        git(self.directory, 'init', '--quiet', '--bare', str(self.remote))
        binaries = self.directory / 'bin'
        binaries.mkdir()
        self.env = dict(os.environ, PATH=str(binaries) + os.pathsep + os.environ['PATH'],
                        STUB_DIRECTORY=str(self.directory), STUB_DRAFT='false', GIT_CONFIG_COUNT='1',
                        GIT_CONFIG_KEY_0=f'url.{self.remote.as_uri()}.insteadOf', GIT_CONFIG_VALUE_0=REMOTE)
        self.executable(binaries / 'gh', '''
import shutil
command = sys.argv[1:3]
if command[0] != 'auth':
    record([argument for argument in sys.argv[1:] if not argument.startswith('/')])
if command == ['release', 'view']:
    print('{"isDraft": %s}' % os.environ['STUB_DRAFT'])
if command == ['release', 'download']:
    receipt = directory / 'publication-receipt.json'
    print(receipt.read_text() if receipt.exists() else sys.exit('no assets match the file pattern'))
if command == ['run', 'download']:
    shutil.copy(directory / 'Store6Kotlin.xcframework.zip', sys.argv[sys.argv.index('--dir') + 1])
if command == ['release', 'upload']:
    shutil.copy(sys.argv[4], directory / 'attached.zip')
''')
        self.executable(binaries / 'xcodebuild', '''
import re, subprocess
options = dict(zip(sys.argv, sys.argv[1:]))
project = (Path(options['-project']) / 'project.pbxproj').read_text()
platform = options['-destination'].removeprefix('generic/platform=')
published = subprocess.run(['git', 'ls-remote', str(directory / 'remote')], capture_output=True, text=True).stdout
record(['xcodebuild', platform, 'published' if published else 'not published'])
if os.environ.get('STUB_FAILURE') == platform:
    sys.exit(65)
package = re.search('repositoryURL = "(.*)";', project)[1]
version = re.search('version = "(.*)";', project)[1]
subprocess.run(['git', 'clone', '--quiet', '--branch', version, package, str(directory / f'package-{platform}')],
               check=True, stderr=subprocess.DEVNULL)
app = Path(options['-archivePath']) / 'Products/Applications/App.app'
executable = app / ('Contents/MacOS/App' if platform == 'macOS' else 'App')
executable.parent.mkdir(parents=True)
executable.write_text('#!/bin/sh\\necho ran >> "${STUB_DIRECTORY}/app-runs"\\ntest "${STUB_FAILURE}" != app\\n')
executable.chmod(0o755)
''')

    def executable(self, path, body):
        path.write_text('''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
directory = Path(os.environ['STUB_DIRECTORY'])
def record(call):
    with (directory / 'calls').open('a') as calls:
        calls.write(json.dumps(call) + '\\n')
''' + body)
        path.chmod(0o755)

    def commit(self, message):
        git(self.checkout, 'add', '--all', '--force')
        git(self.checkout, *AUTHOR, 'commit', '--quiet', '--no-verify', '--no-gpg-sign', '-m', message)

    def run_command(self, *arguments, success=True):
        result = subprocess.run(['python3', '.github/scripts/swift_package.py', *arguments],
                                cwd=self.checkout, env=self.env, text=True, capture_output=True)
        self.assertEqual(result.returncode == 0, success, result.stdout + result.stderr)
        return result

    def calls(self):
        path = self.directory / 'calls'
        return [json.loads(line) for line in path.read_text().splitlines()] if path.exists() else []

    def published(self):
        return git(self.remote, 'for-each-ref', '--format=%(refname)').splitlines()

    def test_a_release_gets_a_tag_that_apps_can_add(self):
        self.run_command('publish')
        self.assertEqual(self.published(), ['refs/tags/6.0.0-alpha04'])
        artifact = re.search(r'name: (store6-swift-framework-.*)', MATRIX)[1]
        artifact = artifact.replace('${{ github.run_id }}', '42').replace('${{ github.run_attempt }}', '2')
        repository = ['--repo', 'MobileNativeFoundation/Store']
        self.assertEqual(self.calls(), [
            ['release', 'view', 'v6.0.0-alpha04', '--json', 'isDraft', *repository],
            ['release', 'download', 'v6.0.0-alpha04', '--pattern', 'publication-receipt.json', '--output', '-', *repository],
            ['run', 'download', '42', '--name', artifact, '--dir', *repository],
            ['release', 'upload', 'v6.0.0-alpha04', '--clobber', *repository],
            ['xcodebuild', 'iOS', 'not published'],
            ['xcodebuild', 'macOS', 'not published'],
        ])
        self.assertEqual((self.directory / 'app-runs').read_text(), 'ran\n')
        # The commit has no parent and only the package's files.
        self.assertEqual(git(self.remote, 'rev-list', '--count', '6.0.0-alpha04'), '1')
        files = git(self.remote, 'ls-tree', '-r', '--name-only', '6.0.0-alpha04').splitlines()
        self.assertEqual({name.split('/')[0] for name in files}, {'LICENSE', 'Package.swift', 'README.md', 'swift'})
        self.assertIn('swift/Sources/Store6/Store.swift', files)
        self.assertIn(git(self.checkout, 'rev-parse', 'HEAD'), git(self.remote, 'log', '-1', '6.0.0-alpha04'))
        manifest = git(self.remote, 'show', '6.0.0-alpha04:Package.swift')
        self.assertIn('url: "https://github.com/MobileNativeFoundation/Store/releases/download/v6.0.0-alpha04/'
                      'Store6Kotlin.xcframework.zip"', manifest)
        attached = (self.directory / 'attached.zip').read_bytes()
        self.assertEqual(attached, self.framework.read_bytes())
        self.assertIn(f'checksum: "{hashlib.sha256(attached).hexdigest()}"', manifest)
        self.assertNotIn('build/', manifest)
        self.assertEqual(re.findall('//.*', manifest.replace('https://', '')), ['// swift-tools-version: 5.9'])
        for platform in ['iOS', 'macOS']:
            package = self.directory / f'package-{platform}'
            self.assertEqual(git(package, 'rev-parse', 'HEAD'), git(self.remote, 'rev-parse', '6.0.0-alpha04'))
            # Like after a release, the app also finds the release tag, which has no manifest.
            self.assertEqual(git(package, 'ls-tree', '--name-only', 'v6.0.0-alpha04'), '')

    def test_a_check_uses_the_local_framework_and_publishes_nothing(self):
        (self.checkout / 'gradle.properties').write_text('VERSION_NAME=6.0.0-SNAPSHOT\n')
        self.run_command('check', str(self.framework))
        self.assertEqual(self.published(), [])
        self.assertEqual([call[0] for call in self.calls()], ['xcodebuild', 'xcodebuild'])
        package = self.directory / 'package-iOS'
        self.assertIn('path: "Store6Kotlin.xcframework.zip"', (package / 'Package.swift').read_text())
        self.assertEqual((package / 'Store6Kotlin.xcframework.zip').read_bytes(), b'framework')

    def test_a_failed_app_stops_the_publication(self):
        for failure in ['iOS', 'macOS', 'app']:
            with self.subTest(failure=failure):
                self.env['STUB_FAILURE'] = failure
                self.run_command('publish', success=False)
                self.assertEqual(self.published(), [])
                for package in self.directory.glob('package-*'):
                    shutil.rmtree(package)
        del self.env['STUB_FAILURE']
        self.run_command('publish')
        self.assertEqual(self.published(), ['refs/tags/6.0.0-alpha04'])

    def test_a_published_version_never_changes(self):
        self.run_command('publish')
        calls = self.calls()
        self.assertIn('already published', self.run_command('publish', success=False).stderr)
        self.assertEqual(self.calls(), calls)

    def assert_refused(self, message):
        self.assertIn(message, self.run_command('publish', success=False).stderr)
        self.assertNotIn('upload', [call[1] for call in self.calls()])
        self.assertEqual(self.published(), [])

    def test_a_draft_gets_no_package(self):
        self.env['STUB_DRAFT'] = 'true'
        self.assert_refused('is a draft')

    def test_only_a_release_with_a_complete_receipt_gets_a_package(self):
        receipt = json.loads(self.receipt.read_text())
        self.receipt.write_text(json.dumps(dict(receipt, publication_status='releasing')))
        self.assert_refused('not of a complete release')
        # A release that someone created by hand.
        self.receipt.unlink()
        self.assert_refused('no assets match')

    def test_only_the_source_of_the_release_can_be_published(self):
        path = self.checkout / 'store6-swift/swift/Sources/Store6/Store.swift'
        path.write_text(path.read_text() + '// Changed\n')
        self.assert_refused('changed files')
        self.commit('Later change')
        self.assert_refused('not of a complete release')

    def test_the_readme_fits_the_published_package(self):
        # The README is at the root of the published commit, where relative links have other targets.
        self.assertEqual(re.findall(r'\]\((?!https://|#)[^)]*\)', README), [])
        version = re.search('(?m)^VERSION_NAME=(.*)$', (ROOT / 'gradle.properties').read_text())[1]
        if not version.endswith('-SNAPSHOT'):
            self.assertIn(f'enter `{version}`', README)
            self.assertIn(f'exact: "{version}"', README)


if __name__ == '__main__':
    unittest.main()
