# Testing with store6-testing

Canonical page: https\://store.mobilenativefoundation.org/docs/store6/guides/testing

Markdown: https\://store.mobilenativefoundation.org/llms/store6/guides/testing.md

Source kind: site-authored; source path: content/docs/store6/guides/testing.mdx

`store6-testing` provides two different ways to test code that uses Store. `FakeStore` replaces
Store at an application boundary. The seam fakes run inside a real Store so the engine still makes
policy decisions. Choose the tier by the behavior the test needs to prove.

> **Note**
>
> `store6-testing` is experimental. Every public declaration in the artifact carries
> `@ExperimentalStoreApi` and can change or be removed in any release. Tests that use it must opt
> in.
> See [API tiers](https://store.mobilenativefoundation.org/llms/store6/concepts/api-tiers.md) for the stability contract.

## Choose a tier

| Tier                             | Use it for                                                             | What the test exercises                                                           |
| -------------------------------- | ---------------------------------------------------------------------- | --------------------------------------------------------------------------------- |
| `FakeStore`                      | ViewModels, presenters, and other Store consumers                      | Scripted `StoreResult` outcomes, deterministic age, and recorded Store calls      |
| Real `store { }` plus seam fakes | Freshness, staleness, watermarks, persistence, and other engine policy | The real engine with a controlled fetcher, source of truth, bookkeeper, and clock |

`FakeStore` records the `Freshness` passed to `stream` and `get`, but it never applies that policy.
Use a real store when a test must prove the behavior in the
[freshness contract](https://store.mobilenativefoundation.org/llms/store6/concepts/freshness.md) or the
[read contract](https://store.mobilenativefoundation.org/llms/store6/concepts/read-contract.md).

`FakeStore.runtime()` returns `null`. The fake produces no key events and doesn't project overlays.
Test runtime events, overlays, and engine policy with a real store.

## Test ViewModels with FakeStore

`FakeStore<K, V>` is a programmable `Store<K, V>`. Its three fetch scripting methods add outcomes to
a FIFO queue for each key:

* `enqueueFetchValue(key, value)` commits a demanded value with `Origin.FETCHER`.
* `enqueueFetchError(key, error, servedStale)` delivers a demanded `StoreResult.Error`.
* `enqueueFetchRevalidated(key, age)` confirms an existing resident value without replacing it.

Enqueueing doesn't emit anything by itself. Each demand consumes at most one queued outcome. Use
`setValue(key, value)` to seed a resident value without consuming a script. It defaults to
`Origin.MEMORY`. The fake's `TestWallClock` starts at epoch millisecond `0`, and its `advanceBy`
and `setEpochMillis` members make `Data.age` deterministic.

Stream failures follow Store's failure rule. They are `StoreResult.Error` values, not thrown
exceptions. `get` on an absent key consumes a queued value or failure, and throws a
`StoreException` when it can't return a value.

`interactions` records every Store call in order. `FakeStoreInteraction` has cases for `Stream`,
`Get`, the key, namespace, and global forms of invalidate and clear, and `Close`.
`clearInteractions()` empties the record without stopping later recording. A `Stream` interaction
is recorded when its cold flow is collected, not when the flow is created.

This sample folds all four result kinds into UI state, asserts the emitted states with Turbine,
checks the recorded stream call, and closes the fake. `UserKey`, `User`, and `UserUiState` are
types that the sample declares above this excerpt.

```kotlin
private class UserViewModel(store: Store<UserKey, User>, key: UserKey, scope: CoroutineScope) {
    val state: StateFlow<UserUiState> =
        store.stream(key)
            .runningFold<StoreResult<User>, UserUiState>(UserUiState.Loading) { previous, result ->
                when (result) {
                    is StoreResult.Loading -> UserUiState.Loading
                    is StoreResult.Data -> UserUiState.Ready(result.value.name, result.refreshing)
                    is StoreResult.Revalidated -> previous // still fresh; keep what is shown
                    is StoreResult.Error -> UserUiState.Failed(result.error)
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, UserUiState.Loading)
}

@OptIn(ExperimentalStoreApi::class)
class UserViewModelSampleTest {
    @Test
    fun viewModel_rendersLoadingDataAndErrorFromFakeStore() = runTest {
        val fake = FakeStore<UserKey, User>()
        val key = UserKey("42")
        fake.enqueueFetchValue(key, User("42", "Matt"))
        val vm = UserViewModel(fake, key, backgroundScope)
        vm.state.test {
            assertIs<UserUiState.Loading>(awaitItem())
            assertEquals("Matt", assertIs<UserUiState.Ready>(awaitItem()).name)

            fake.enqueueFetchError(key, TestStoreResults.fetchError("refresh users/42 failed: server 500. Retry later."), servedStale = true)
            fake.invalidate(key)
            assertTrue(assertIs<UserUiState.Ready>(awaitItem()).refreshing) // stale shown while refreshing
            assertIs<StoreError.Fetch>(assertIs<UserUiState.Failed>(awaitItem()).error)
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals("42", fake.interactions.filterIsInstance<FakeStoreInteraction.Stream>().single().key.canonicalId())
        fake.close()
    }
}
```

> **Note**
>
> `FakeStore` calls `yield` after every frame it emits. This delivers more frames than the engine
> does, so `StateFlow` and `stateIn` consumers can assert each lifecycle frame without conflation. A
> passing `FakeStore` test doesn't prove that a consumer handles a real store's conflation. It also
> doesn't prove freshness behavior, because the fake records `Freshness` but never applies it.

## Test policy with a real store

Put the seam fakes into a real `store { }` when the test is about the engine's decisions:

* `FakeFetcher` holds a FIFO queue of `FetcherResult` values for each key. Its ordered
  `invocations` include the nullable ETag that a conditional fetch plan passed. A call with no
  scripted result returns a descriptive `FetcherResult.Error` unless the test replaces
  `onUnscripted`. The [fetcher guide](https://store.mobilenativefoundation.org/llms/store6/guides/fetchers.md) explains conditional requests
  and the result types.
* `FakeSourceOfTruth` uses versioned cells, so writing an equal value still emits. Deletes emit
  `null`, readers never complete, and the fake passes `SourceOfTruthContractKit` on every target.
* `FakeBookkeeper` uses one sequence for successes, stale marks for each key, and watermarks. Its
  rule is `max(perKeyMark, namespaceWatermark, globalWatermark) > (lastSuccessSequence ?: 0)`.
  Watermarks never reset. Share one instance across rebuilt stores to simulate bookkeeping that
  survives a process restart.

This setup installs all three fakes and a clock that the test controls:

```kotlin
@OptIn(ExperimentalStoreApi::class)
fun userStoreForPolicyTests(): Store<UserKey, User> {
    val fetcher = FakeFetcher<UserKey, User>()
    val sourceOfTruth = FakeSourceOfTruth<UserKey, User>()
    val bookkeeper = FakeBookkeeper()
    val clock = TestWallClock()

    return store {
        fetcher(fetcher)
        persistence(sourceOfTruth)
        bookkeeper(bookkeeper)
        wallClock(clock)
    }
}
```

This tier runs the real engine with controlled boundaries. Add the seam configuration that the
policy under test needs, such as an overlay. Don't expect `FakeStore` to approximate it.

The [mutations testing guide](https://store.mobilenativefoundation.org/llms/store6/mutations/testing.md) covers journal storage, deterministic
crash scenarios, and projector purity.

### Run fetches in virtual time

A store runs its fetches on `Dispatchers.Default`, so `runTest` doesn't control them. To run them in
virtual time and close the store when the test ends, add two builder calls inside `runTest`:

```kotlin
dispatcher(StandardTestDispatcher(testScheduler))
parentScope(backgroundScope)
```

Fetches then count as background work, so `advanceUntilIdle` doesn't wait for them. Await the result
or call `advanceTimeBy`. Value ages still come from the wall clock, so keep `wallClock(clock)` to
control them. Don't pass the `TestScope` itself to `parentScope`, because the test then can't
complete until the store closes. `mutationStore` has the same two options.

## Certify custom seams with contract kits

The contract kits turn seam requirements into inherited tests. Extend
`SourceOfTruthContractKit<K, V>`, return a fresh source of truth for each test, and provide two keys
in one namespace, one key in another namespace, and distinct values. Every inherited `@Test` runs on
every target that the test class compiles for.

This example comes from the kit's KDoc:

```kotlin
class MySourceOfTruthContractTest : SourceOfTruthContractKit<MyKey, MyValue>() {
    override fun createSourceOfTruth() = MySourceOfTruth()
    override val keyA = MyKey("users", "a")
    override val keyB = MyKey("users", "b")
    override val keyOtherNamespace = MyKey("teams", "a")
    override fun value(index: Int) = MyValue("value-$index")
}
```

`BookkeeperContractKit` needs only a fresh bookkeeper. Among its contracts, the kit verifies that
record identity comes from `(key.namespace.value, key.canonicalId())`, not the key's concrete
class.

This example also comes from the kit's KDoc:

```kotlin
class MyBookkeeperContractTest : BookkeeperContractKit() {
    override fun createBookkeeper() = MyBookkeeper()
}
```

### Run the checks without `@Test`

Extending a kit doesn't run every check. The checks that are public functions without `@Test` each
need a test in your class that calls them:

```kotlin
@Test
fun cancelledCaller() = mutations_cancelledCaller_obeyOutcome()
```

* **`SourceOfTruthContractKit`**: the functions that start with `mutations_` and `transactions_`
  check cancellation and rollback. The `transactions_` functions apply to a
  `TransactionalSourceOfTruth`.
* **`BookkeeperContractKit`**: the remaining functions check watermark order, `forget`, storage
  failures, and cancellation.

Checks that take a fixture parameter also need a fault fixture wired into your storage boundary.

Read the [persistence guide](https://store.mobilenativefoundation.org/llms/store6/guides/persistence.md) for the contracts these suites
certify. The [Room adapter](https://store.mobilenativefoundation.org/llms/store6/room.md) and
[SQLDelight adapter](https://store.mobilenativefoundation.org/llms/store6/sqldelight.md) are concrete implementations that run the kits.

## Build results in tests

`StoreResult`, `StoreError`, and `StoreException` have internal constructors. `TestStoreResults`
constructs them for tests and delegates to the seam's `StoreResults` factory.

It covers every result state with `loading`, `data`, `revalidated`, and `error`. It creates
throwable wrappers with `exception`, and it has factories for `Fetch`, `Persistence`, `Conversion`,
`FreshnessUnsatisfiable`, `Conflict`, and `Missing` errors. By default, `data` uses
`Origin.MEMORY`, zero age, and `false` for `isStale` and `refreshing`.

Use these factories to script `FakeStore` or to build an expected result, instead of calling
internal constructors.
