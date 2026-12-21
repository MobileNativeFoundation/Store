# benchmarks

`benchmarks` is an unpublished JVM harness for Store v6. It measures collector
attachment plus the time from write to final observation, end to end, under
a controlled schedule against the raw Source of Truth flow. It also records
evidence, both structural and measured, for the overhead of configured `noop`
telemetry compared with unset telemetry. It is not a published artifact and not a public API.

## Run

From the repository root:

```shell
./gradlew :benchmarks:benchmark
./gradlew :benchmarks:smokeBenchmark
./gradlew :benchmarks:calibrateBenchmark
```

`benchmark` is the default local profile. `smokeBenchmark` is the short CI
shape, which only reports. `calibrateBenchmark` uses three forks and is the only
profile whose results can support a proposal for a performance target, and only
when you run it on a documented, quiet machine that is plugged in.

Result JSON is discovered recursively beneath
`benchmarks/build/reports/benchmarks/`. The timestamped layout observed
with `kotlinx-benchmark` 0.4.17 is not a stable path contract.

Start from a clean report directory. From the repository root, this snippet
requires exactly one JSON result that is not empty and is structurally valid before
summarizing it. It sorts parameter names before rendering them.

```shell
reports_dir="benchmarks/build/reports/benchmarks"
report_count="$(
  find "$reports_dir" -type f -name '*.json' -print |
    wc -l |
    tr -d ' '
)"
test "$report_count" -eq 1
report="$(find "$reports_dir" -type f -name '*.json' -print)"
jq -e '
  type == "array" and
  length > 0 and
  all(.[];
    (.benchmark | type == "string" and length > 0) and
    (.primaryMetric.score | type == "number") and
    (.primaryMetric.scoreUnit | type == "string" and length > 0)
  )
' "$report" >/dev/null
jq -r '
  .[] |
  [
    .benchmark,
    ((.params // {}) |
      to_entries |
      sort_by(.key) |
      map("\(.key)=\(.value)") |
      join(",")),
    (.primaryMetric.score | tostring),
    .primaryMetric.scoreUnit
  ] |
  @tsv
' "$report"
```

Treat a clean invocation as valid only when it produces one JSON array that is
not empty, with the expected benchmark inventory and numeric primary metrics.

## What the numbers mean

1. **The measured ratio.** The metric is the `storeStream` / `rawSotFlow`
   ratio of average times for a timed invocation measured end to end. Within each invocation, W=1000
   begins only after every collector receives a public result and observes one
   readiness marker write that is unique to the epoch. That precondition is outside W but
   inside the timed operation. The score includes collector launch, attachment,
   readiness, the W schedule, and final observation. It is not pure latency for W
   alone or cost per emission. Both sides can conflate intermediate writes.
   `paced=true` cooperatively yields the writer. It is not an acknowledgement or
   a guarantee that all writes are observed. `paced=false` is
   burst/conflation.
2. **Headline and topology boundary.** `collectors=1` is the headline for engine
   overhead because both sides use `FakeSourceOfTruth` with matching reader
   multiplicity and common write cost. `collectors=8` is fanout/topology data:
   raw opens eight reader chains while Store shares one upstream and fans out.
   It does not isolate engine overhead.
3. **Dispatch hops count.** Store's `Dispatchers.Default` engine hops are part
   of Store cost. The raw side cooperates on `runBlocking`.
4. **The claim of zero overhead with telemetry off is structural plus measured.**
   Structural tests and code establish that unset telemetry remains null and
   allocates no fetch mark.
   The comparison of `none` with `noop` estimates the incremental overhead of configured `noop` telemetry relative to
   unset: the branches taken when telemetry is not null, the mark, and virtual calls that do nothing. It does not prove
   literal zero cost or bound total machinery against an engine without telemetry.
   The ABBA allocation probe covers only the resident path on the caller thread. A
   local JMH GC profiler, when available, covers allocations across threads.
5. **Hosted CI is smoke grade.** Hosted numbers must not support a performance
   target. Only a local `calibrate` result from a quiet machine can support a target
   proposal.
6. **No numeric CI gate exists.** Until a numeric performance target is
   adopted, workflows validate execution and schema only. They contain no
   performance threshold.
7. **Invocation isolation.** Every stream invocation with multiple writes uses
   readiness and sentinel values that are unique to the epoch. Stores close per trial,
   and each trial is scoped to a thread. Cold stores close per invocation.

## CI boundary

The blocking `:benchmarks:build` step in
`.github/workflows/store6.yml` compiles the harness and executes every benchmark
body once through smoke tests. It guards against rot and is not a performance gate.

`.github/workflows/benchmarks.yml` runs `smokeBenchmark`, validates the
result shape, and uploads the JSON in a measurement lane that does not block and only
reports. It remains outside the release gate, which requires green results at the exact head commit. Workflows must not
assert a timing or allocation threshold until a numeric performance target is
adopted.
