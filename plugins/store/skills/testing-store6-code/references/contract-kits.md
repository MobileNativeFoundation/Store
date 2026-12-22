# Contract kits

A contract kit is an abstract test class. Extend it, return your implementation, and the inherited tests run on every target that compiles the class. Use one for each storage class that you write. `RoomSourceOfTruth`, `SqlDelightSourceOfTruth`, and their bookkeepers already pass these kits in the Store repository.

| Kit | Artifact | You provide |
| --- | --- | --- |
| `SourceOfTruthContractKit<K, V>` | `store6-testing` | `createSourceOfTruth()`, `keyA`, `keyB`, `keyOtherNamespace`, `value(index)` |
| `BookkeeperContractKit` | `store6-testing` | `createBookkeeper()` |
| `MutationJournalStorageContractKit` | `store6-mutations-testing` | `createStorage()`, `reopenStorage(previous)` |
| `MutatorPurityContractKit<K, V, A, S>` | `store6-mutations-testing` | `createSubject()` |

## Source of truth and bookkeeper

```kotlin
@OptIn(ExperimentalStoreApi::class)
class UserSourceOfTruthTest : SourceOfTruthContractKit<UserKey, User>() {
    override fun createSourceOfTruth(): SourceOfTruth<UserKey, User> = UserFileSourceOfTruth()
    override val keyA = UserKey("a")
    override val keyB = UserKey("b")
    override val keyOtherNamespace = UserKey("a", StoreNamespace("archived-users"))
    override fun value(index: Int) = User("$index", "name-$index")

    @Test
    fun cancelledCaller() = mutations_cancelledCaller_obeyOutcome()
}

@OptIn(ExperimentalStoreApi::class)
class UserBookkeeperTest : BookkeeperContractKit() {
    override fun createBookkeeper(): Bookkeeper = UserFileBookkeeper()

    @Test
    fun globalWatermark() = globalWatermark_coversNeverSeenKeys()

    @Test
    fun laterSuccess() = laterSuccess_clearsOnlyEarlierStalenessForItsKey()

    @Test
    fun oneSequence() = marksAndSuccesses_shareOneMonotoneSequence()

    @Test
    fun forget() = forget_removesRecordAndPreservesWatermarks()

    @Test
    fun forgetNamespace() = forgetNamespace_removesOnlyMatchingRecordsAndPreservesWatermarks()

    @Test
    fun forgetAll() = forgetAll_removesRecordsAndPreservesWatermarks()
}
```

**Some checks don't run by inheritance.** They are public functions without `@Test`, and each needs a test that calls it, as above. The remaining ones take a fixture:

| Function | Fixture |
| --- | --- |
| `mutations_throwBeforeCommit_preserveRowsAndNotifications`, `mutations_externalCancellationAtCommit_obeyOutcome` | `SourceOfTruthFaultFixture` |
| `transactions_externalCancellationAtCommit_obeyOutcome` | `SourceOfTruthFaultFixture` that holds a `TransactionalSourceOfTruth` |
| `maintenance_throwBeforeCommit_preservesStatus`, `maintenance_externalCancellationAtCommit_obeysOutcome` | `BookkeeperFaultFixture` |
| `status_storageFailure_propagatesAndRecovers`, `status_externalCancellation_propagatesAndRecovers` | `BookkeeperStatusFaultFixture` |

A fault fixture must call `faults.reach(MutationFaultPoint.BeforeCommit)` inside your storage transaction, and `faults.reach(MutationFaultPoint.AfterCommit)` right after the commit. A wrapper around the public method does not test the transaction. If your class is a `TransactionalSourceOfTruth`, also call `transactions_throw_preserveRowsAndNotifications()`.

- `createSourceOfTruth()` and `createBookkeeper()` must return an empty instance each time. For a database, create a new one for each call and close it in `@AfterTest`.
- `keyA` and `keyB` share a namespace. `keyOtherNamespace` must be in another one.
- Values for different indexes must not be equal.

## Journal

Only a custom `MutationJournalStorage` needs this. `reopenStorage(previous)` returns a new adapter over the same stored data:

```kotlin
@OptIn(ExperimentalStoreApi::class)
class FileJournalTest : MutationJournalStorageContractKit() {
    private val fileOf = mutableMapOf<MutationJournalStorage, String>()

    override fun createStorage(): MutationJournalStorage = open(newJournalPath())

    override fun reopenStorage(previous: MutationJournalStorage): MutationJournalStorage =
        open(fileOf.getValue(previous))

    private fun open(path: String): MutationJournalStorage =
        FileJournalStorage(path).also { storage -> fileOf[storage] = path }
}
```

Every check in this kit runs by inheritance, including simulated crashes before and after a commit.

## Projectors

A projector must give the same result for the same base and arguments, because the store calls it many times. The kit calls it repeatedly, checks that it does not change its inputs, and changes the outside values that you name:

```kotlin
@OptIn(ExperimentalStoreApi::class)
class RenameProjectorTest : MutatorPurityContractKit<UserKey, User, Rename, Pair<String, String>>() {
    private var locale = "en-US"

    override fun createSubject() =
        mutatorPuritySubject<UserKey, User, Rename, Pair<String, String>>(
            id = "rename-user",
            version = 1,
            codec = RenameCodec,
            stales = { _, _ -> StaleSet(keys = emptySet(), namespaces = emptySet()) },
            samples =
                listOf(
                    MutatorPuritySample(
                        name = "rename a user",
                        newBase = { MutationPresence.Present(User("42", "Ada")) },
                        newArgs = { Rename("Grace") },
                    ),
                ),
            snapshotValue = { user -> user.id to user.name },
            ambientProbes =
                listOf(
                    MutatorAmbientProbe(
                        name = "locale",
                        enterBaseline = { locale = "en-US" },
                        enterChanged = { locale = "tr-TR" },
                        restore = { locale = "en-US" },
                    ),
                ),
            project = { base, args ->
                when (base) {
                    is MutationPresence.Present -> MutationPresence.Present(renameUser(base.value, args))
                    MutationPresence.Absent -> null
                }
            },
        )
}
```

- Put the projection in a named function, such as `renameUser`, and call it from both the registry and this test. The kit tests only the lambda that you pass here.
- `newBase` and `newArgs` must build new objects on each call.
- The kit cannot find outside state by itself. Add one probe for each value that the projector could read by mistake.
- At least one sample and one probe are required.
