Releasing
========

Store 6 follows the release policy in [STABILITY.md](./STABILITY.md). `VERSION_NAME` in
[`gradle.properties`](./gradle.properties) is the single version source. The publication
manifest, BOM, and STABILITY release column must describe the same shipping artifacts.

## Preparing a release

1. Select the release version, release date, next alpha target, and community issue resolved by
   a named conformance guarantee. Prepare the matching `CHANGELOG.md` section. Immutable releases
   require exactly one `## [VERSION] (YYYY-MM-DD)` heading and nonempty notes without unfinished
   placeholders. Draft notes are not publication evidence.
2. Set the root `VERSION_NAME`. A release tag requires a version without `-SNAPSHOT`. Manual
   CI dispatch accepts snapshots only. Module properties must not override the root version.
   Local publication verification reads this same property, so there is no second version to edit.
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
6. After the release owner approves, merge and tag the release commit, then push the tag to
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
[`.github/release-manifest.json`](./.github/release-manifest.json), which lists seventeen libraries
plus the BOM at this revision. Manifest entries are published artifact IDs such as
`store6-core`. The controller removes the manifest's `artifact_prefix` (`store6-`) to get the
Gradle project path, so `store6-core` publishes through `:core`. Publication receipts record the
artifact IDs. Immutable publication uses `publishAndReleaseToMavenCentral`.
Snapshots use `publishToMavenCentral`. The rest of the publication metadata also comes from the
root [`gradle.properties`](./gradle.properties): the group, the version, and the
`mobilenativefoundation` / Mobile Native Foundation developer identity written into every
generated POM. Credentials and signing material come from CI secrets. Local fixtures exercise
these steps with command stubs and do not establish signed Central deployment.

Before immutable Maven publication, CI reserves a draft GitHub Release for the tag. It records
an attempted module before invoking Maven and appends each completed module to
`publication-receipt.json`. The receipt, validation evidence, and notes are uploaded as an
Actions artifact before the GitHub Release is made public. Existing release records block
automatic publication of the same immutable version again.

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

## Partial publication and record repair

Inspect the original run's receipt before taking another publication action. A failed command
can leave Central state uncertain. Reconcile the attempted module with Central and the recorded
inventory. Do not treat a failed workflow as proof that no artifacts were released. Published
Maven versions are immutable, and removing a GitHub record does not undo Maven publication.

When the receipt records every shipping module as complete but the GitHub record failed, run
[`Store6 release record repair`](./.github/workflows/store6-release-record.yml) with the release
tag, original CI run ID, and original attempt. Start with a dry run:

```shell
gh workflow run store6-release-record.yml --repo MobileNativeFoundation/Store --ref store6 \
  -f release_tag=v6.0.0-alpha01 -f source_run_id=RUN_ID -f source_run_attempt=1 -f dry_run=true
```

Replace `RUN_ID` with the ID of the CI run that published the tag. The dry run makes every check,
downloads the receipt, and prints the `gh release` commands without running them. If it passes, run
the command again with `-f dry_run=false`.

The workflow checks the tag and source and downloads that attempt's preserved receipt. It only
uploads the receipt and updates GitHub notes and release visibility. It never invokes Maven.
Repeating this record repair is supported. Incomplete or missing receipts require reconciliation
before repair and are rejected by this workflow.

Full suite results and release provenance and receipt artifacts are retained for 90 days. Ordinary
matrix and root build failure reports are retained for 7 days. Preserve those raw reports before
day 7. Check artifact resolution from Central and the final GitHub record before you
announce availability or replace installation text that applies only to the prerelease.

## After the release

Set the root `VERSION_NAME` to the next development version. Preserve the released source SHA,
artifact inventory, BOM and POM inventory, consumer evidence, release receipt, notes, and known limitations.
Keep the selected target for the next alpha in the published notes.
