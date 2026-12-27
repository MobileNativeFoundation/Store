import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

from release_control import root_version

ROOT = Path(__file__).resolve().parents[2]
FILES = ['LICENSE', 'store6-swift/Package.swift', 'store6-swift/README.md', 'store6-swift/swift']
LOCAL_FRAMEWORK = 'path: "build/XCFrameworks/release/Store6Kotlin.xcframework"'
AUTHOR = ['-c', 'user.name=github-actions[bot]',
          '-c', 'user.email=41898282+github-actions[bot]@users.noreply.github.com']
# The first setting removes the helpers of the machine.
GH_CREDENTIALS = ['-c', 'credential.helper=', '-c', 'credential.helper=!gh auth git-credential']


def run(*command, **options):
    return subprocess.run([str(argument) for argument in command], check=True, text=True, **options)


def git(repository, *arguments):
    return run('git', '-C', repository, *arguments, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE).stdout.strip()


def tag(repository, name, tree, message):
    git(repository, 'update-ref', f'refs/tags/{name}', git(repository, *AUTHOR, 'commit-tree', tree, '-m', message))


def create_package(repository, version, framework):
    """Creates a Git repository in which the tag `version` is a commit with only the package's files.

    `framework` replaces the path of the local build in the manifest.
    """
    for name in git(ROOT, 'ls-files', *FILES).splitlines():
        target = repository / name.removeprefix('store6-swift/')
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy(ROOT / name, target)
    path = repository / 'Package.swift'
    manifest = path.read_text()
    if manifest.count(LOCAL_FRAMEWORK) != 1:
        raise ValueError(f'store6-swift/Package.swift must contain this once: {LOCAL_FRAMEWORK}')
    # The comments describe the local build, except the first line, which Swift Package Manager reads.
    manifest = re.sub(r'(?m)^ +//.*\n', '', manifest)
    path.write_text(manifest.replace(LOCAL_FRAMEWORK, framework))
    git(repository, 'init', '--quiet')
    git(repository, 'add', '--all', '--force')
    tag(repository, version, git(repository, 'write-tree'),
        f'Store {version} for Swift Package Manager\n\nCreated from {git(ROOT, "rev-parse", "HEAD")}.')


def build_app(repository, version):
    """Archives an app that adds the package by its URL, and runs the archived Mac app."""
    # A release also has the tag `v<version>`, whose commit has no manifest at its root.
    tag(repository, f'v{version}', git(repository, 'mktree'), 'No manifest')
    with tempfile.TemporaryDirectory() as directory:
        app = Path(directory) / 'App'
        shutil.copytree(ROOT / '.github/swift-package-app', app)
        project = app / 'App.xcodeproj/project.pbxproj'
        project.write_text(project.read_text().replace('PACKAGE_URL', repository.as_uri())
                           .replace('PACKAGE_VERSION', version))
        for platform in ['iOS', 'macOS']:
            archive = app / f'{platform}.xcarchive'
            run('xcodebuild', 'archive', '-quiet', '-project', project.parent, '-scheme', 'App',
                '-destination', f'generic/platform={platform}', '-archivePath', archive,
                '-derivedDataPath', app / 'build', 'CODE_SIGNING_ALLOWED=NO')
            product = archive / 'Products/Applications/App.app'
            for file in sorted(product.rglob('*')):
                if file.is_file():
                    import zlib
                    print(f'{platform}: {file.stat().st_size:,} bytes in {file.relative_to(product)}, '
                          f'{len(zlib.compress(file.read_bytes())):,} compressed', flush=True)
                    if file.name == 'App':
                        subprocess.run(['file', str(file)])
                        subprocess.run(['nm', '-u', str(file)])
        run(archive / 'Products/Applications/App.app/Contents/MacOS/App', timeout=60)


def check(framework, version):
    with tempfile.TemporaryDirectory() as directory:
        repository = Path(directory) / 'Store'
        repository.mkdir()
        shutil.copy(framework, repository)
        create_package(repository, version, f'path: "{framework.name}"')
        build_app(repository, version)


def publish(version, name):
    release = f'v{version}'
    remote = f'https://github.com/{name}.git'
    if git(ROOT, 'status', '--porcelain', '--untracked-files=no'):
        raise ValueError('the checkout has changed files')
    if git(ROOT, 'ls-remote', remote, f'refs/tags/{version}'):
        raise ValueError(f'the Swift package {version} is already published')

    def gh(*arguments):
        return run('gh', *arguments, '--repo', name, stdout=subprocess.PIPE).stdout

    if json.loads(gh('release', 'view', release, '--json', 'isDraft'))['isDraft']:
        raise ValueError(f'the GitHub Release {release} is a draft; complete it, then publish the Swift package')
    # Someone can create a release by hand, or move the tag of a failed one to another commit.
    receipt = json.loads(gh('release', 'download', release, '--pattern', 'publication-receipt.json', '--output', '-'))
    commit = git(ROOT, 'rev-parse', 'HEAD')
    if (receipt.get('publication_status'), receipt.get('source_sha')) != ('complete', commit):
        raise ValueError(f'the receipt of the GitHub Release {release} is not of a complete release of {commit}')

    with tempfile.TemporaryDirectory() as directory:
        run_id = receipt['run_id']
        gh('run', 'download', run_id, '--name', f'store6-swift-framework-{run_id}-{receipt["run_attempt"]}',
           '--dir', directory)
        framework = Path(directory) / 'Store6Kotlin.xcframework.zip'
        gh('release', 'upload', release, framework, '--clobber')
        url = f'https://github.com/{name}/releases/download/{release}/{framework.name}'
        checksum = hashlib.sha256(framework.read_bytes()).hexdigest()
        repository = Path(directory) / 'Store'
        repository.mkdir()
        create_package(repository, version, f'url: "{url}",\n            checksum: "{checksum}"')
        build_app(repository, version)
        git(repository, *GH_CREDENTIALS, 'push', remote, f'refs/tags/{version}')


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest='command', required=True)
    commands.add_parser('check').add_argument('framework', type=Path, help='the zip file of Store6Kotlin.xcframework')
    commands.add_parser('publish')
    args = parser.parse_args()
    version = root_version(ROOT)
    if args.command == 'check':
        check(args.framework, version)
    else:
        publish(version, json.loads((ROOT / '.github/release-manifest.json').read_text())['repository'])


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        print(f'ERROR: {error}', file=sys.stderr)
        sys.exit(1)
