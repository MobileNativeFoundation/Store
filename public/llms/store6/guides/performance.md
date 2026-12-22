# Performance and overhead

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/guides/performance

Markdown: https\://store.mobilenativefoundation.org/llms/store6/guides/performance.md

Source kind: site-authored; source path: content/docs/store6/guides/performance.mdx

> **Note**
>
> The benchmark harness gives measurements, not performance guarantees.

## Run the benchmark harness

`benchmarks` is a JVM harness in the Store repository. It is not a published artifact and not a
public API. It measures collector attachment plus the time from a write to its final observation,
end to end, against a raw source of truth flow. It also measures the overhead of a configured telemetry
sink with empty handlers compared with unset telemetry.

Run one of its three profiles from the repository root:

```shell
./gradlew :benchmarks:benchmark
./gradlew :benchmarks:smokeBenchmark
./gradlew :benchmarks:calibrateBenchmark
```

| Profile              | Use                                                                              |
| -------------------- | -------------------------------------------------------------------------------- |
| `benchmark`          | Default local profile.                                                           |
| `smokeBenchmark`     | Short run that checks the harness executes and reports valid results.            |
| `calibrateBenchmark` | Longer local profile with three forks. Use it for numbers you intend to compare. |

Smoke results show that the harness ran. They don't support a performance target. Only a
`calibrateBenchmark` result from a quiet machine that is plugged in can support one.

The harness writes result JSON under `benchmarks/build/reports/benchmarks/`. The timestamped
folders below that directory are not a stable path, so search the directory recursively.

## Read the ratio

The main metric is the average time ratio of `storeStream` to `rawSotFlow` for one timed
invocation. Both sides use the same `FakeSourceOfTruth` and the same write schedule. The 1,000
writes start only after every collector receives a result and observes a readiness marker. That
readiness step is outside the 1,000 writes but inside the timed operation.

The score includes collector launch, attachment, readiness, the write schedule, and final
observation. It is not write latency, per emission latency, or proof that every intermediate write
was observed. Both sides can conflate intermediate writes. `paced=true` yields the writer
cooperatively and is not an acknowledgement protocol. `paced=false` writes in a burst.

| Cell           | What it compares                                                          | How to read it                                              |
| -------------- | ------------------------------------------------------------------------- | ----------------------------------------------------------- |
| `collectors=1` | One Store collector and one raw reader over the same fake source of truth | Engine overhead, because reader count and write cost match. |
| `collectors=8` | Store shares one upstream and fans out. Raw opens eight reader chains     | Fan out behavior. It doesn't isolate engine overhead.       |

The engine hops onto `Dispatchers.Default`, and that cost counts as Store cost. The raw side runs on
the `runBlocking` thread. The ratio doesn't remove that difference.

## Compare unset and empty telemetry

With telemetry unset, the install point stays null, call sites take their null path, and fetches
allocate no duration mark. The `none` versus `noop` benchmark compares that path with a configured
sink whose handlers keep their default empty bodies. The difference covers the non null branches,
the fetch duration mark, and the virtual calls into the empty handlers.

This comparison estimates the added cost of a configured sink with empty handlers. It doesn't prove zero cost,
and it doesn't compare against an engine built without telemetry.

The [devtools guide](https://store.mobilenativefoundation.org/llms/store6/guides/devtools.md) explains the cost of an installed logger or
monitor.

## Where next

* [Important defaults](https://store.mobilenativefoundation.org/llms/store6/important-defaults.md) lists the zero configuration behavior that
  the benchmark setup depends on.
* [Memory, eviction, and store lifecycle](https://store.mobilenativefoundation.org/llms/store6/concepts/memory-and-lifecycle.md) explains the
  per key engines and shared reader pipeline that the measurements cover.
* [Devtools and the inspector](https://store.mobilenativefoundation.org/llms/store6/guides/devtools.md) covers the installed telemetry path.
