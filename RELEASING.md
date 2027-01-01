Releasing
========

Store 6 follows the release policy in [STABILITY.md](./STABILITY.md). `VERSION_NAME` in
[`gradle.properties`](./gradle.properties) is the single version source. The publication
manifest, BOM, and STABILITY release column must describe the same shipping artifacts. Only STABILITY
lists `store6-swift`, because the [Swift package](#the-swift-package) isn't on Maven Central.

## Preparing a release

1. Select the release version, release date, next alpha target, and community issue resolved by
   a named conformance guarantee. Prepare the matching `CHANGELOG.md` section. Immutable releases
   require exactly one `## [VERSION] (YYYY-MM-DD)` heading and nonempty notes without unfinished
   placeholders. Draft notes are not publication evidence.
2. Set the root `VERSION_NAME`. A release tag requires a version without `-SNAPSHOT`. Manual CI
   dispatch publishes snapshots only. With `central_trial=true`, it runs a [trial
   deployment](#trying-the-release-upload) instead, which publishes nothing. Module properties must
   not override the root version. Local publication verification reads this same property. Each release
   also publishes `store6-swift/README.md`, so change the version there too, in the steps for Xcode and
   in the example of a `Package.swift`.
3. Regenerate changed modules' JVM, Android, and KLIB ABI output with their `apiDump` tasks.
   If source that is exposed to Swift changed, run `./gradlew refreshSwiftDumps`, inspect generated output,
   and run `./gradlew checkSwiftDumps`. Commit generated output with its source changes.
4. Validate the candidate's complete matrix, publication metadata, examples, and external
   consumers. Keep the source revision, command, environment, task outcome, test identifiers,
   failures, skips, and artifact inventory with the candidate. Compilation, KLIB file existence,
   cached results, and fresh test execution are different evidence classes.
5. Open the release pull request. Changes listed in `.github/docs-sync-sources.txt` require the
   `docs-sync-ack` label. The label acknowledges the synchronization work. It does not establish
   that the documentation site has synchronized. Verify the site separately before claiming it
   is ready.
6. If the Gradle publication setup, `release_control.py`, `ci.yml`, or the list of shipping
   artifacts changed since the last trial or release, run a [trial
   deployment](#trying-the-release-upload) from the branch of the release pull request.
7. After the release owner approves, merge and tag the release commit, then push the tag to
   `MobileNativeFoundation/Store`. The tag must be exactly `v${VERSION_NAME}`. A new source,
   configuration, or version change requires validation at that new revision.

## Publication gate

[CI](./.github/workflows/ci.yml) permits publication only in `MobileNativeFoundation/Store`.
It requires the root build, release workflow fixtures, all six jobs in the reusable
[Store6 matrix](./.github/workflows/store6.yml), and the
[full mutations suite](./.github/workflows/store6-full-jvm.yml). The documentation
acknowledgment check runs only on pull requests and is not a release tag job. Required jobs must succeed at the
source SHA that was checked out, the workflow run, the attempt, and the root version before publication begins. Every required
job records those values. The matrix census and the full suite census reject missing or mismatched job
records, so reusing success from an earlier attempt cannot authorize publication.

The full mutations suite executes once, split across five jobs on `ubuntu-latest`.
`full-mutations-jvm` runs `:mutations:jvmTest`, which carries every test class except the
model checking class. The `lincheck` matrix has four shards and runs `:mutations:lincheckTest` over the
101 scenarios of the pinned plan (100 generated from the seed plus one curated). The scenarios are split
round robin by index across the four shards (26/25/25/25). The matrix does not fail fast, and every lane must
pass. Each lane records its own execution with
`release_control.py full-suite-execution`, and `validation-evidence` aggregates those records with
`release_control.py full-suite`.

The JVM test task disables cache and `UP-TO-DATE` reuse when `store6.fullJvmSuite` is set.
`lincheckTest` disables both unconditionally, and `jvmTest` always excludes the Lincheck class.
Compilation caching remains available. Each result artifact records task outcome, executed test
identifiers, XML hashes, and run provenance, and each record also carries its task, its shard,
its executed class list, and, for a shard, its scenario indices. The gate proves that the shards
cover scenarios 0 through 100 exactly once and that the Lincheck class never ran in the jvmTest
lane. Missing, cached, incomplete, and failed test evidence cannot satisfy the gate. A first
failure is retained in that Actions run's summary and result artifact for classification. It is not
rerun unchanged to get a green result.

Beyond that union of scenario coverage, two more checks run per shard. Every shard's
`store6-lincheck-scenarios` marker line prints a plan digest that `release_control.py` requires to
equal its pinned `LINCHECK_SCENARIO_DIGEST`, which
[`test_workflow_contract.py`](./.github/scripts/tests/test_workflow_contract.py) in turn pins
equal to `SCENARIO_DIGEST`, the golden constant in
[`LincheckScenarioPlan.kt`](./mutations/src/jvmTest/kotlin/org/mobilenativefoundation/store6/mutations/LincheckScenarioPlan.kt).
A shard that validated a different plan (a changed `SCENARIO_SEED`, a changed curated scenario, or a
changed thread or actor shape) fails the gate instead of passing unnoticed. Separately, Lincheck's own
`= Iteration k / n =` lines are counted out of the console log and must equal the shard's planned
scenario count, so a shard that stopped short of its plan (a hang or an early abort) fails even
where the Gradle task itself reported success.

When the plan legitimately changes (a new `SCENARIO_SEED`, a different curated scenario, or a
changed thread or actor shape), regenerate the digest from the new plan and update the constant in
both `LincheckScenarioPlan.kt` (`SCENARIO_DIGEST`) and `release_control.py`
(`LINCHECK_SCENARIO_DIGEST`). `test_workflow_contract.py` fails the build until the two agree
again.

Both checks depend on Gradle test output that carries no other role in the build:
`testLogging.showStandardStreams` in [`mutations/build.gradle.kts`](./mutations/build.gradle.kts)
and `.logLevel(LoggingLevel.INFO)` in
[`MutationJournalLincheckTest`](./mutations/src/jvmTest/kotlin/org/mobilenativefoundation/store6/mutations/MutationJournalLincheckTest.kt)
are gate inputs. Removing either one hides the marker or iteration lines from the evidence
recorder.

The first hosted execution of this gate, measured on `ubuntu-latest` on 2026-09-11, took
51 minutes end to end, with the jvmTest lane under 2 minutes and the shards between 36 and
51 minutes.

A Lincheck `Unable to transform` diagnostic in the console log or XML `system-err` output
also rejects the run, even when test cases pass, because the affected class might have run without model checking
instrumentation. Inspect the preserved diagnostic before changing or repeating the candidate.

Local publication verification requires the consumable artifact, POM, and Gradle module metadata
for every expected module and target publication. Missing or unexpected target publications fail
validation.

The publication controller reads the shipping modules from
[`.github/release-manifest.json`](./.github/release-manifest.json), which lists twenty one libraries
plus the BOM at this revision. Manifest entries are published artifact IDs such as
`store6-core`. The controller removes the manifest's `artifact_prefix` (`store6-`) to get the
Gradle project path, so `store6-core` publishes through `:core`. Publication receipts record the
artifact IDs. The rest of the publication metadata also comes from the
root [`gradle.properties`](./gradle.properties): the group, the version, and the
`mobilenativefoundation` / Mobile Native Foundation developer identity written into every
generated POM. Credentials and signing material come from CI secrets. Local fixtures exercise
these steps with command stubs and a local stand in for Central. They do not establish signed Central
deployment.

Before immutable Maven publication, CI reserves a draft GitHub Release for the tag. The receipt,
validation evidence, and notes are uploaded as an Actions artifact before the GitHub Release is made
public. Existing release records block automatic publication of the same immutable version again.

### One deployment for each release

A release is one Maven Central deployment that contains every shipping module. The controller works in
this order and writes each step to `publication-receipt.json`:

1. One Gradle run builds, signs, and stages every module in `build/central-staging`. This run doesn't
   receive the Central credentials.
2. The controller checks the staged files. Every artifact in the manifest must be present at the release
   version, every target that the Gradle metadata names must be present, the BOM must match the
   manifest, and every file must have a signature and checksums.
3. It uploads the files as one bundle, without the SHA-256 and SHA-512 checksums and the checksums of
   signatures, which Central doesn't need. Central validates the bundle and then holds it.
4. It compares the artifacts that Central reports with the staged publications.
5. It sends one request to publish the deployment and waits until Central reports `PUBLISHED`.

Step 5 is the only step that can't be undone. If an earlier step fails, no module is released.

A snapshot has no deployment. CI publishes snapshots one module at a time with `publishToMavenCentral`,
and a later snapshot replaces an earlier one.

### Trying the release upload

A trial runs steps 1 through 4 with the release credentials and then drops the deployment. It never
sends the publish request. It uses a version that no release uses, made from the root version
without `-SNAPSHOT`, the run ID, and the attempt. For `6.0.0-SNAPSHOT`, an example is
`6.0.0-trial50853509674.1`. To start a trial, name the branch to try after `--ref`. This command
tries `store6`:

```shell
gh workflow run ci.yml --repo MobileNativeFoundation/Store --ref store6 -f central_trial=true
```

The run skips the test matrix and the snapshot publication. Its record is the `central-trial` Actions
artifact, and `publication_status` is `dropped` when the trial succeeds. If the record has
a `deployment_id` and any other status, drop that deployment on the
[Central deployments page](https://central.sonatype.com/publishing/deployments). If the status is
`uploading`, look there for a deployment with the trial version and drop it. Don't publish a trial
deployment.

### The Swift package

Swift Package Manager finds the versions of a package by the tags of its repository, and reads only
the `Package.swift` at the root. The commit of a release tag, such as `v6.0.0-alpha04`, has none there.
So each release gets a second tag without `v`, such as `6.0.0-alpha04`, on a commit that has no parent
and contains only the Swift package. If a version has both tags, Swift Package Manager uses the one
without `v`.

The Swift code uses the Kotlin code as a compiled framework. The job `swift-facade` of the test matrix
builds this framework, tests it, and saves it as an Actions artifact. After the `publish` job, the job
`publish-swift-package` runs [`swift_package.py publish`](./.github/scripts/swift_package.py), which
works in this order:

1. It fails if the tag without `v` exists.
2. It fails if the GitHub Release is a draft, or if the attached `publication-receipt.json` is missing,
   isn't `complete`, or names another commit.
3. It downloads the framework that the run in the receipt has tested, and attaches it to the GitHub
   Release as `Store6Kotlin.xcframework.zip`.
4. It creates the commit. Its `Package.swift` contains the URL and the checksum of the attached file.
5. It makes release builds of a small app for iOS and macOS that adds this commit as a package, and runs
   the Mac app.
6. It pushes the tag without `v`.

From then on, don't move, replace or delete the two tags, the GitHub Release, or the attached framework.
Apps that use this version need them to build. GitHub's setting for immutable releases must stay off,
because step 3 adds a file to a public release.

If the job fails, the end of its log shows the failed step:

| Failed step | What to do |
| --- | --- |
| 1 | Nothing. The Swift package of this version is already published. |
| 2 | Follow [Failed releases and record repair](#failed-releases-and-record-repair). Then repeat the job. |
| 3 or 6 | Repeat the job. If GitHub doesn't let the job write to the repository, run the script on a Mac. |
| 4 or 5 | Repeat the job. If it fails again, the script or the package has a mistake. Fix it for the next version, and add to the release notes that this version has no Swift package. |

To repeat the job, open the run of `ci.yml` for the release tag and click the two arrows next to the job's
name. Don't choose **Re-run all jobs**, because `publish` fails for a release that exists already. You can
repeat the job for 30 days. After that, GitHub doesn't repeat the run, and has deleted the saved framework.

To run the script on a Mac, you need Apple silicon, Xcode, and the `gh` command, signed in with an account
that can push to this repository. Run this in a checkout of the release tag:

```shell
python3 .github/scripts/swift_package.py publish
```

For each pull request, `swift-facade` runs `swift_package.py check`. It does steps 4 and 5 with the
framework as a file in the commit instead of a URL, and publishes nothing.

## Workflows on the default branch

GitHub runs schedules only from the default branch, and it offers manual runs only for workflows
that exist there. `main` is the default branch and holds Store 5. It has a small file for each of
two Store 6 workflows. Each file starts the workflow of the same name on `store6`:

| File on `main` | What it starts on `store6` |
| --- | --- |
| `store6-full-jvm.yml` | The full mutations suite, daily at 05:17 UTC or on request |
| `store6-release-record.yml` | The release record repair, on request |

The files on `main` don't check out code or read secrets. When you add, rename, or remove an input
of the release record repair on `store6`, change the file on `main` too. When Store 6 moves to
`main`, replace both files with the `store6` versions.

A push to `main` publishes Store 5 at its current version. When you merge a change to these files,
put `[skip ci]` in the merge commit message.

The run on `main` succeeds as soon as it starts the workflow on `store6`. To see the result of the
daily suite, open the run on `store6`.

To publish a snapshot, `VERSION_NAME` on `store6` must end in `-SNAPSHOT`. Run:

```shell
gh workflow run ci.yml --repo MobileNativeFoundation/Store --ref store6
```

## Failed releases and record repair

Read `publication_status` in the original run's receipt before you take another publication action.
Published Maven versions are immutable, and removing a GitHub record does not undo Maven publication.

| `publication_status` | What happened | What to do |
| --- | --- | --- |
| `staging` | The build or the check of the staged files failed. Nothing was uploaded. | Start again. |
| `uploading` | The upload failed, or its answer was lost. Nothing is released. | Look for the deployment on the [Central deployments page](https://central.sonatype.com/publishing/deployments) and drop it if it exists. Then start again. |
| `validating` | Central rejected the deployment, or CI did not see `VALIDATED` within 60 minutes. CI did not send the publish request. | Read the error in the run log. If Central is still validating, wait for the result, because Central refuses to drop a deployment that it is validating. Then drop the deployment and start again. If someone published the deployment by hand, run the record repair when its state is `PUBLISHED`. |
| `validated` | The artifacts that Central reports differ from the staged publications. Nothing is released. | Read the difference in the run log. Drop the deployment and start again. |
| `releasing` | CI sent the publish request but did not see `PUBLISHED`. Central refused the publish request or a status request, publication failed, or CI waited more than 120 minutes. | Open `deployment_id` on the Central deployments page. If its state is still `VALIDATED`, publish it there. If its state is `PUBLISHING`, wait. When its state is `PUBLISHED`, run the record repair. If its state is `FAILED`, don't start again. Contact [Central support](mailto:central-support@sonatype.com). |
| `complete` | Every module is released. | If the GitHub record failed, run the record repair. |

If the run saved no receipt, look on the Central deployments page for a deployment with the name
`org.mobilenativefoundation.store-VERSION`. If Central accepted the upload, the run log has the deployment
ID. If there is no deployment, start again. If Central is still validating or publishing it, wait for the
result. If its state is `VALIDATED`, drop it and start again. If its state is `FAILED`, don't start again,
because the run may have sent the publish request. Contact Central support. If its state is `PUBLISHED`,
complete the GitHub Release by hand, because the record repair needs a receipt. This version then gets
no Swift package, because the job `publish-swift-package` needs a receipt too.

Releases through `6.0.0-alpha02` used one deployment for each module. In their receipts, `partial`
means that the modules in `published_modules` were sent for release and the state of
`attempting_module` is unknown. The record repair rejects a `partial` receipt. Don't start again,
because some modules can already be released. Check each module on Central.

To start again, delete the draft GitHub Release and keep the tag, then rerun all jobs of the run. Rerunning
only the failed jobs is rejected, because every validation job must belong to the same attempt. If the
fix needs a new commit, merge it, delete the tag, and tag the new commit. The version is still unused on
Central.

If a snapshot run fails, you can start a new one at any time.

When the release is on Central but the GitHub record is incomplete, run
[`Store6 release record repair`](./.github/workflows/store6-release-record.yml) with the release
tag, original CI run ID, and original attempt. Start with a dry run:

```shell
gh workflow run store6-release-record.yml --repo MobileNativeFoundation/Store --ref store6 \
  -f release_tag=v6.0.0-alpha01 -f source_run_id=RUN_ID -f source_run_attempt=1 -f dry_run=true
```

Replace `RUN_ID` with the ID of the CI run that published the tag. The dry run makes every check,
downloads the receipt, and prints the `gh release` commands without running them. If it passes, run
the command again with `-f dry_run=false`.

The workflow checks the tag and source and downloads that attempt's preserved receipt. If the receipt is
not `complete`, the workflow asks Central for the state of the recorded deployment and continues only if
that state is `PUBLISHED`. It then uploads the receipt and updates GitHub notes and release visibility. It
never invokes Maven and never uploads, publishes, or drops a deployment. Repeating this record repair is
supported. After the repair, repeat the job `publish-swift-package` of the original run.

Full suite results and release provenance and receipt artifacts are retained for 90 days. Ordinary
matrix and root build failure reports are retained for 7 days. Preserve those raw reports before
day 7. Check artifact resolution from Central and the final GitHub record before you
announce availability or replace installation text that applies only to the prerelease.

## After the release

Set the root `VERSION_NAME` to the next development version. Preserve the released source SHA,
artifact inventory, BOM and POM inventory, consumer evidence, release receipt, notes, and known limitations.
Keep the selected target for the next alpha in the published notes.

Save the journals that this version writes, so that each later version is tested against them. When the
version resolves from Maven Central, run this command with the released version:

```shell
./gradlew -p tooling/journal-fixtures run -PstoreVersion=6.0.0-alpha04
```

Commit the new file in `mutations-sqldelight/src/jvmTest/resources/released-journals`.
`ReleasedJournalUpgradeTest` reads every file in that folder. In the same commit, add the version to the list
in that test, so that the test fails if the file goes missing. Don't change or remove the file of an earlier
version.
