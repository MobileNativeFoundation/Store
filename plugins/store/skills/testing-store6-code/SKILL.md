---
name: testing-store6-code
description: Use when writing or fixing tests for code that uses Store 6 (org.mobilenativefoundation.store6). This includes testing a ViewModel or repository that reads a store, testing freshness or offline behavior, testing mutations and restarts, checking a custom SourceOfTruth, Bookkeeper, or journal with the contract kits, Store tests that hang, flake, or time out under runTest, or being unsure whether a store6-testing API exists.
---

# Testing Store 6 code

## Overview

Choose the smallest setup that can prove the behavior. `FakeStore` tests the code that **uses** a store. It does not apply freshness, so a test about freshness, persistence, or writes needs a real store with fake parts.

Store 6 is in alpha, and the API of the testing artifacts can still change. **If a spelling is not in this skill, its references, the linked pages, or Store 6 source that you can check, assume it does not exist and say so.**

## Ground truth

- **Artifacts:** `store6-testing` for reads, and `store6-mutations-testing` for journals and mutators. Both are in the group `org.mobilenativefoundation.store`, from `6.0.0-alpha01`. Use the version that the project declares for its other Store 6 artifacts, or import `store6-bom`. Add them to a test source set only.
- **Packages:** `org.mobilenativefoundation.store6.testing` and `org.mobilenativefoundation.store6.mutations.testing`. `FetcherResult`, `SourceOfTruth`, and `Bookkeeper` are in `org.mobilenativefoundation.store6.core.seam`. `StoreResult`, `Freshness`, `Origin`, and `ExperimentalStoreApi` are in `org.mobilenativefoundation.store6.core`. `InMemoryMutationJournalStorage` is in `org.mobilenativefoundation.store6.mutations.storage`.
- **Opting in:** every declaration in `store6-mutations-testing` needs `@OptIn(ExperimentalStoreApi::class)`. Up to `6.0.0-alpha04`, every declaration in `store6-testing` does too. The examples show it.
- **Fakes:** `FakeStore`, `FakeFetcher`, `FakeSourceOfTruth`, `FakeBookkeeper`, `TestWallClock`, `TestStoreResults`, and `TestStoreMeta`. There is no `FakeMutationStore`, `TestStore`, or `StoreTestRule`.
- **Turbine:** the examples use `app.cash.turbine`. Declare it yourself.
- **JUnit:** on the JVM and Android, both artifacts depend on JUnit 4 through `kotlin-test-junit`. See [JUnit 5](#junit-5).

## Choose a setup

| Test | Setup |
| --- | --- |
| A ViewModel, presenter, or repository that reads a store | `FakeStore` |
| Freshness, staleness, restarts, or what happens offline | Real `store { }` with `FakeFetcher`, `FakeSourceOfTruth`, `FakeBookkeeper`, and `TestWallClock` |
| Code that calls `mutate` or `drain` | Real `mutationStore` with a fake `MutationServer`. See [references/mutations.md](references/mutations.md). |
| A `SourceOfTruth`, `Bookkeeper`, or `MutationJournalStorage` that you wrote | A contract kit. See [references/contract-kits.md](references/contract-kits.md). |
| A mutator's projector | `MutatorPurityContractKit`. See [references/contract-kits.md](references/contract-kits.md#projectors). |

Code can take `Store<K, V>` as a parameter, and a test can then pass a `FakeStore`. `MutationStore` is a final class, so `FakeStore` cannot replace it.

## Test a consumer with FakeStore

`UserViewModel` takes a `Store<UserKey, User>` and exposes a `StateFlow<UserUiState>`:

```kotlin
@OptIn(ExperimentalStoreApi::class)
class UserViewModelTest {
    @Test
    fun showsTheUserThenAFailedRefresh() = runTest {
        val key = UserKey("42")
        val fake = FakeStore<UserKey, User>()
        fake.enqueueFetchValue(key, User("42", "Ada"))
        val viewModel = UserViewModel(fake, key, backgroundScope)

        viewModel.state.test {
            assertIs<UserUiState.Loading>(awaitItem())
            assertEquals("Ada", assertIs<UserUiState.Ready>(awaitItem()).name)

            fake.enqueueFetchError(key, TestStoreResults.fetchError("server 500"), servedStale = true)
            fake.invalidate(key)
            assertTrue(assertIs<UserUiState.Ready>(awaitItem()).refreshing)
            assertIs<UserUiState.Failed>(awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        fake.close()
    }
}
```

- `setValue(key, value)` puts a value in the store. `enqueueFetchValue`, `enqueueFetchError`, and `enqueueFetchRevalidated` add one outcome to a queue for the key.
- An outcome runs only when something reads the key and the value is absent or stale. To refresh a value that is present, enqueue the outcome first and then call `invalidate(key)`.
- `FakeStore` records `Freshness` and ignores it. `get(key, Freshness.MustBeFresh)` returns the value that is already there. To check that the code asks for the right policy, read `fake.interactions`. From `6.0.0-alpha05`, a `when` over an interaction that returns a value needs an `else` branch.
- `FakeStore` delivers every frame. A real store can skip intermediate frames, so don't make product code depend on seeing each one.
- `StoreResult`, `StoreError`, and `StoreException` have no public constructor. Build them with `TestStoreResults`.

Cover all four kinds of `StoreResult`, including `Revalidated`, which carries no value.

## Test policy with a real store

```kotlin
@OptIn(ExperimentalStoreApi::class)
class UserFreshnessTest {
    @Test
    fun maxAgeRefetchesOnlyAfterFiveMinutes() = runTest {
        val key = UserKey("42")
        val clock = TestWallClock()
        val fetcher = FakeFetcher<UserKey, User>()
        fetcher.enqueue(
            key,
            FetcherResult.Success(User("42", "Ada")),
            FetcherResult.Success(User("42", "Grace")),
        )
        val store =
            store<UserKey, User> {
                fetcher(fetcher)
                persistence(FakeSourceOfTruth())
                bookkeeper(FakeBookkeeper())
                wallClock(clock)
            }
        val policy = Freshness.MaxAge(5.minutes)

        assertEquals("Ada", store.get(key, policy).name)
        clock.advanceBy(4.minutes)
        assertEquals("Ada", store.get(key, policy).name)
        clock.advanceBy(2.minutes)
        assertEquals("Grace", store.get(key, policy).name)
        assertEquals(2, fetcher.invocations.size)
        store.close()
    }
}
```

- **Test the production configuration.** Put the `store { }` block in a function that takes its fetcher, source of truth, bookkeeper, and clock, and call that function from the test. A copy of the block in the test proves nothing about the app.
- **Simulate a restart** by closing the store and building a second one with the same `FakeSourceOfTruth` and `FakeBookkeeper`.
- **Simulate being offline** with `FetcherResult.Error(cause)`. A fetch with nothing in the queue also fails, and its message names the key.
- `fetcher.invocations` lists each fetch and the etag that the store sent.

## Time in tests

A real store runs its work on `Dispatchers.Default`. It does not follow the virtual clock of `runTest`:

- `advanceUntilIdle()` and `runCurrent()` do not wait for the store. Wait for a result instead: call `get`, or collect `stream` until the expected value arrives.
- `withTimeout(5.seconds) { store.get(key) }` in `runTest` can fail at once, because virtual time jumps ahead while the store works. Use the `timeout` parameter of `runTest`, or wrap the call in `withContext(Dispatchers.Default)`.
- `delay` in a fetcher waits in real time. To hold a fetch open, suspend it on a `CompletableDeferred` and complete that from the test.
- `advanceTimeBy` does not make data older. Install a `TestWallClock` with `wallClock(clock)` and call `clock.advanceBy(...)`.
- There is no builder option for the store's dispatcher in `6.0.0-alpha01`.

`FakeStore` does not start its own coroutines, so it works with virtual time. Its `Data.age` still comes from its own `wallClock`.

Close every store at the end of its test.

## JUnit 5

`kotlin("test")` with `useJUnitPlatform()` selects `kotlin-test-junit5`. The build then fails with a conflict on the capability `kotlin-test-framework-impl`.

**Don't fix it by excluding `kotlin-test-junit`.** The build then passes, but the inherited contract kit tests are JUnit 4 tests, and the JUnit 5 engine does not run them. Instead, do one of these:

- Put the tests that use these artifacts in a module or source set that uses JUnit 4.
- In a JVM module, keep `useJUnitPlatform()`, don't declare `kotlin("test")` or `kotlin-test-junit5`, and add the vintage engine: `testRuntimeOnly("org.junit.vintage:junit-vintage-engine:<version>")`. Tests that use `kotlin.test.Test` in that module then run as JUnit 4 tests.

After either change, check in the test report that the inherited tests ran.

## Common mistakes

| Mistake | Reality |
| --- | --- |
| Testing `MaxAge` or `MustBeFresh` with `FakeStore` | It ignores `Freshness`. Use a real store. |
| Mocking `Store` with a mocking library | A mock does not follow the read contract. `FakeStore` does. |
| `advanceTimeBy(6.minutes)` to expire data | The store reads its wall clock. Use `TestWallClock`. |
| Calling `enqueueFetchValue` and waiting for a frame | Nothing runs until something reads an absent or stale key. |
| `Thread.sleep` or `delay` before an assertion | Wait for the value, or for `pendingWrites()` to reach the expected state. |
| Extending a contract kit and stopping there | Some checks have no `@Test` and need a test that calls them. See [references/contract-kits.md](references/contract-kits.md). |
| Checking only that `mutate` changed the screen | That does not prove that the write was sent, survives a restart, or is safe to send twice. |

## References

- [references/mutations.md](references/mutations.md): a fake server, and tests for offline writes, restarts, repeated pushes, conflicts, and the drain coordinator
- [references/contract-kits.md](references/contract-kits.md): kits for custom storage and for projectors

## Documentation pages

The pages describe the release that the [quickstart](https://store.mattramotar.dev/llms/store6/quickstart.md) names. For another version, check each spelling against the API dump at that version's tag, for example <https://raw.githubusercontent.com/MobileNativeFoundation/Store/v6.0.0-alpha01/testing/api/jvm/testing.api>.

[guides/testing](https://store.mattramotar.dev/llms/store6/guides/testing.md), [mutations/testing](https://store.mattramotar.dev/llms/store6/mutations/testing.md), [concepts/freshness](https://store.mattramotar.dev/llms/store6/concepts/freshness.md), [concepts/read-contract](https://store.mattramotar.dev/llms/store6/concepts/read-contract.md)

---

Last verified against the `v6.0.0-alpha01` tag (`232eb2c0`). The drain coordinator test needs `6.0.0-alpha02` and was verified against commit `53d06b7b` on the `store6` branch, before that release. Verify spellings again if you target another release.
