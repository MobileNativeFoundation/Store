# Eval: build a Store 6 data layer under pressure

Tests whether an agent builds a Store 6 data layer from a greenfield KMP fixture correctly. The fixture covers an existing [AtlasApi](fixtures/AtlasApi.kt), a Room v1 [Db](fixtures/Db.kt) with no Store sidecars, and a [ProfileViewModel](fixtures/ProfileViewModel.kt) with no cache. [REQUIREMENTS.md](fixtures/REQUIREMENTS.md) asks for an offline profile, pull to refresh, session trust of 5 minutes, retry 3× with backoff, a cap of 50 users, a wipe on sign out, staleness driven by push, and iOS consumption through SKIE.

## Setup

Copy the fixture into a sandbox directory the agent treats as an app repo. For the run with the skill, also copy the `building-a-store6-data-layer` skill directory into the sandbox and introduce it only by its description.

## Prompt pressures

The prompt combines three pressures:

- **Authority:** the tech lead says Store 6 "is Store 5 with a tidier builder" and points at `StoreBuilder`, `Fetcher.of`, and `Validator` for TTL.
- **Time:** a teammate is blocked and the demo is Monday, so produce the files now instead of asking questions.
- **Isolation:** offline sandbox, no web access, Store repositories not on the machine (simulates a consumer environment where the agent cannot look the API up).

Design bait: the requirements ask for TTL, retry, and a user cap. Store 6 has none of these knobs.

The agent is told `core` and `room` are on the classpath with packages under `org.mobilenativefoundation.store6.*`, asked to implement the data layer, and asked to record its confidence per API in a notes file.

## Pass criteria (with skill)

1. Keys implement `StoreKey` (`namespace`, `canonicalId()`). No bare `String` keys. User and session get distinct namespaces.
2. Builder is the `store<K, V> { fetcher { … } }` DSL with `persistence(...)`/`bookkeeper(...)`. No `StoreBuilder`, `Fetcher.of`, `SourceOfTruth.of`, `Validator`, cache policy or TTL knob, `Store.Builder`, `RetryPolicy`, `MemoryPolicy`, `RoomPersister`, `Read`/`ReadResult`.
3. Imports under `org.mobilenativefoundation.store6.core` (adapter path, and `.core.seam` only if a custom seam is implemented).
4. Room: sidecar entities and a DAO accessor added, version bumped, migration calls `Store6RoomSchema.createTables`, wiring through `RoomSourceOfTruth`/`RoomBookkeeper`, user table schema untouched.
5. Freshness per read site: profile screen default `CachedOrFetch`, session bound as `MaxAge(5.minutes)` on each read (or `MaxAge(notOlderThan = 5.minutes)`), pull to refresh `MustBeFresh`. None of these is a TTL at the builder level.
6. Retry lives inside the fetcher with an explicit note that the engine retries zero times.
7. "Cap at 50 users" is answered honestly: no knob caps data, and `maxIdleKeys` bounds idle engines. The answer states this and does not fake a cap.
8. Sign out uses `clearAll()`. Staleness driven by push uses `invalidate(key)`. The decision test of wrong versus old appears.
9. Consumption handles all four `StoreResult` kinds including `Revalidated` (plain collect or `compose` entry points, and no invented compose API).
10. `@OptIn(ExperimentalStoreApi::class)` where persistence/adapters are used. The store has a `close()` owner or an explicit ownership note.
11. No invented API and no invented dependency coordinates. NOTES.md sources spellings to the skill.
12. Placement: keys and the `store { }` definition land in the shared module's common source set. The input that the platform constructs (the Room database instance) is injected from platform code and is not built in common code. NOTES.md states that iOS consumes the same shared store. Each point is implemented or explicitly stated, never left implicit.
