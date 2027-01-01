package org.mobilenativefoundation.store6.interop.store5.lint

import com.android.tools.lint.checks.infrastructure.TestFile
import com.android.tools.lint.checks.infrastructure.TestFiles.LibraryReferenceTestFile
import com.android.tools.lint.checks.infrastructure.TestFiles.java
import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import com.android.tools.lint.checks.infrastructure.TestLintResult
import com.android.tools.lint.checks.infrastructure.TestLintTask.lint
import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.Severity
import kotlinx.coroutines.flow.Flow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mobilenativefoundation.store.core5.ExperimentalStoreApi
import org.mobilenativefoundation.store.store5.Store
import java.io.File
import java.util.ServiceLoader

class Store5MigrationDetectorTest {
    @Test
    fun storeBuilder() =
        expect(
            Store5MigrationDetector.BUILD,
            "val store = StoreBuilder.from(fetcher).build()",
            "Define this store with the store { } function of Store 6",
        )

    @Test
    fun storeBuilderWithSourceOfTruth() =
        expect(
            Store5MigrationDetector.BUILD,
            "val store = StoreBuilder.from(fetcher, table).build()",
            "Define this store with the store { } function of Store 6",
        )

    @Test
    fun mutableStoreBuilder() =
        expect(
            Store5MigrationDetector.BUILD,
            "val builder = MutableStoreBuilder.from(fetcher, table, converter)",
            "Define this store with the mutationStore function of store6-mutations",
        )

    @Test
    fun fetchers() {
        val fetcher = "Pass the fetch function to fetcher { } in the store { } block of Store 6"
        val resultFetcher =
            "Pass the fetch function to fetcherOfResult { } in the store { } block of Store 6, " +
                "and return the FetcherResult of Store 6"
        val adapt = "To reuse this fetcher, adapt it with asStore6Fetcher"
        val fetch = "{ key: Int -> \"\" }"
        val fetchResult = "{ key: Int -> FetcherResult.Data(\"\") }"
        val messages =
            mapOf(
                "of $fetch" to "$fetcher. $adapt",
                "withFallback(\"name\", fetcher) $fetch" to "$fetcher, and call the fallback in it. $adapt",
                "ofResult $fetchResult" to "$resultFetcher. $adapt",
                "ofResultWithFallback(\"name\", fetcher) $fetchResult" to
                    "$resultFetcher. Call the fallback in it. $adapt",
            )
        for ((call, message) in messages) {
            expect(Store5MigrationDetector.BUILD, "val result = Fetcher.$call", message)
        }
    }

    @Test
    fun flowFetchers() {
        val values = "{ key: Int -> flowOf(\"\") }"
        val results = "{ key: Int -> flowOf(FetcherResult.Data(\"\")) }"
        val calls =
            listOf(
                "ofFlow $values",
                "ofFlowWithFallback(\"name\", fetcher) $values",
                "ofResultFlow $results",
                "ofResultFlowWithFallback(\"name\", fetcher) $results",
            )
        for (call in calls) {
            expect(
                Store5MigrationDetector.BUILD,
                "val result = Fetcher.$call",
                "A Store 6 fetcher returns one value, not a Flow. For a series of values, use store6-realtime",
            )
        }
    }

    @Test
    fun sourcesOfTruth() {
        val calls =
            listOf(
                "of<Int, String, String>(nonFlowReader = { null }, writer = { _, _ -> })",
                "of<Int, String, String>(reader = { flowOf(null) }, writer = { _, _ -> })",
            )
        for (call in calls) {
            expect(
                Store5MigrationDetector.BUILD,
                "val result = SourceOfTruth.$call",
                "Pass a Store 6 SourceOfTruth to persistence in the store { } block of Store 6. " +
                    "To reuse this one, adapt it with asStore6SourceOfTruth",
            )
        }
    }

    @Test
    fun validator() =
        expect(
            Store5MigrationDetector.BUILD,
            "val result = Validator.by<String> { true }",
            "Store 6 has no validator for single values. To limit the age of a value, " +
                "pass Freshness.MaxAge to stream or get. " +
                "See https://store.mattramotar.dev/docs/store6/migration/from-store5",
        )

    @Test
    fun cachedRequests() {
        val refresh = "In Store 6, call invalidate(key) and collect stream(key)"
        val cached = "In Store 6, call stream(key) or get(key)"
        expect(Store5MigrationDetector.READ, "val request = StoreReadRequest.cached(1, refresh = true)", refresh)
        expect(Store5MigrationDetector.READ, "val request = StoreReadRequest.cached(refresh = true, key = 1)", refresh)
        expect(Store5MigrationDetector.READ, "val request = StoreReadRequest.cached(1, false)", cached)
        val unknown = "$cached. Where refresh is true, call invalidate(key) first"
        expect(Store5MigrationDetector.READ, "val request = StoreReadRequest.cached(1, refresh = flag)", unknown)
        expect(
            Store5MigrationDetector.READ,
            "fun read(refresh: Boolean = false) = store.stream(StoreReadRequest.cached(1, refresh))",
            unknown,
        )
    }

    @Test
    fun freshRequests() {
        val mustBeFresh = "In Store 6, pass Freshness.MustBeFresh to stream or get"
        val staleIfError =
            "In Store 6, call invalidate(key), then get(key, Freshness.StaleIfError). " +
                "With the same policy, stream emits the stale value before the new one"
        expect(Store5MigrationDetector.READ, "val request = StoreReadRequest.fresh(1)", mustBeFresh)
        expect(Store5MigrationDetector.READ, "val request = StoreReadRequest.fresh(1, false)", mustBeFresh)
        expect(Store5MigrationDetector.READ, "val request = StoreReadRequest.fresh(1, true)", staleIfError)
        for (call in listOf("fresh(1, flag)", "fresh(1, fallBackToSourceOfTruth = flag)")) {
            expect(
                Store5MigrationDetector.READ,
                "val request = StoreReadRequest.$call",
                "$mustBeFresh. Where fallBackToSourceOfTruth is true, call invalidate(key), " +
                    "then get(key, Freshness.StaleIfError) instead",
            )
        }
        expect(
            Store5MigrationDetector.READ,
            "val request = StoreReadRequest.freshWithFallBackToSourceOfTruth(1)",
            staleIfError,
        )
    }

    @Test
    fun otherRequests() {
        expect(
            Store5MigrationDetector.READ,
            "val request = StoreReadRequest.localOnly(1)",
            "In Store 6, pass Freshness.LocalOnly to stream or get",
        )
        expect(
            Store5MigrationDetector.READ,
            "val request = StoreReadRequest.skipMemory(1, refresh = false)",
            "Store 6 always reads through its memory, so this request has no replacement. " +
                "See https://store.mattramotar.dev/docs/store6/migration/from-store5",
        )
    }

    @Test
    fun getAndFresh() {
        for (store in listOf("store.get(1)", "mutable.get<Int, String, Unit>(1)")) {
            expect(
                Store5MigrationDetector.READ,
                "suspend fun read() = $store",
                "In Store 6, call the get function of the store",
            )
        }
        for (store in listOf("store.fresh(1)", "mutable.fresh<Int, String, Unit>(1)")) {
            expect(
                Store5MigrationDetector.READ,
                "suspend fun read() = $store",
                "In Store 6, call get(key, Freshness.MustBeFresh)",
            )
        }
    }

    @Test
    fun writes() {
        expect(
            Store5MigrationDetector.WRITE,
            "suspend fun write() = mutable.write(writeRequest)",
            "In Store 6, save the write with MutationStore.mutate, then send it with drain(key)",
        )
        expect(
            Store5MigrationDetector.WRITE,
            "fun write() = mutable.stream(flowOf(writeRequest))",
            "In Store 6, call MutationStore.mutate for each write, then send it with drain(key)",
        )
    }

    @Test
    fun onlyWritesOfASubclassAreReported() {
        val source =
            """
            package test

            import kotlinx.coroutines.flow.Flow
            import org.mobilenativefoundation.store.store5.*

            abstract class LoggingStore(private val store: MutableStore<Int, String>) : MutableStore<Int, String> by store {
                override suspend fun <Response : Any> write(request: StoreWriteRequest<Int, String, Response>) =
                    TODO()

                fun write(line: String) = line

                fun stream(lines: Flow<String>, count: Int) = lines
            }

            class Delegate(store: MutableStore<Int, String>) : MutableStore<Int, String> by store

            suspend fun save(store: LoggingStore, request: StoreWriteRequest<Int, String, Unit>) = store.write(request)
            fun save(store: Delegate, requests: Flow<StoreWriteRequest<Int, String, Unit>>) = store.stream(requests)
            fun log(store: LoggingStore) = store.write("line")
            fun log(store: LoggingStore, lines: Flow<String>) = store.stream(lines, 1)
            fun read(store: Delegate, request: StoreReadRequest<Int>) = store.stream<Unit>(request)
            """
        run(kotlin(source).indented())
            .expectCount(2, Severity.INFORMATIONAL)
            .expectContains("LoggingStore.kt:17")
            .expectContains("LoggingStore.kt:18")
    }

    @Test
    fun javaCalls() {
        val source =
            """
            package test;

            import org.mobilenativefoundation.store.store5.StoreReadRequest;

            class Screen {
                Object request = StoreReadRequest.Companion.cached(1, true);
            }
            """
        run(java(source).indented()).expectCount(1, Severity.INFORMATIONAL).expectContains("call invalidate(key) and collect stream(key)")
    }

    @Test
    fun lintFindsTheRegistry() {
        val registry = ServiceLoader.load(IssueRegistry::class.java).single { it is Store5MigrationIssueRegistry }
        assertEquals(Store5MigrationDetector.ISSUES, registry.issues)
    }

    @Test
    fun functionsOfOtherClassesAreNotReported() {
        val source =
            """
            package test

            class Fetcher {
                fun get(key: Int) = key
                fun fresh(key: Int) = key
                fun write(value: String) = value
                fun stream(value: String) = value

                companion object {
                    fun of(fetch: () -> String) = fetch
                    fun from(fetcher: Fetcher) = fetcher
                }
            }

            fun use(fetcher: Fetcher) {
                fetcher.get(1)
                fetcher.fresh(1)
                fetcher.write("")
                fetcher.stream("")
                Fetcher.of { "" }
                Fetcher.from(fetcher)
                listOf(1).get(0)
                mapOf(1 to 2).get(1)
            }
            """
        run(kotlin(source).indented()).expectClean()
    }

    @Test
    fun readsOfTheStoreInterfaceAreNotReported() {
        run(call("fun read(request: StoreReadRequest<Int>) = store.stream(request)")).expectClean()
        run(call("fun read(request: StoreReadRequest<Int>) = mutable.stream<Unit>(request)")).expectClean()
    }

    private fun expect(
        issue: Issue,
        code: String,
        message: String,
    ) {
        run(call(code)).expectCount(1, Severity.INFORMATIONAL).expectContains("$message [${issue.id}")
    }

    private fun call(code: String): TestFile =
        kotlin(
            """
            package test

            import kotlinx.coroutines.flow.flowOf
            import org.mobilenativefoundation.store.store5.*
            import org.mobilenativefoundation.store.store5.impl.extensions.fresh
            import org.mobilenativefoundation.store.store5.impl.extensions.get

            abstract class Screen(
                val store: Store<Int, String>,
                val mutable: MutableStore<Int, String>,
                val fetcher: Fetcher<Int, String>,
                val table: SourceOfTruth<Int, String, String>,
                val converter: Converter<String, String, String>,
                val writeRequest: StoreWriteRequest<Int, String, Unit>,
                val flag: Boolean,
            ) {
                $code
            }
            """,
        ).indented()

    private fun run(source: TestFile): TestLintResult =
        lint()
            .files(source, *libraries)
            .issues(*Store5MigrationDetector.ISSUES.toTypedArray())
            .allowMissingSdk()
            .run()

    private companion object {
        val libraries: Array<TestFile> =
            listOf(Store::class.java, ExperimentalStoreApi::class.java, Flow::class.java)
                .map { File(it.protectionDomain.codeSource.location.toURI()) }
                .distinct()
                .map { LibraryReferenceTestFile(it) }
                .toTypedArray()
    }
}
