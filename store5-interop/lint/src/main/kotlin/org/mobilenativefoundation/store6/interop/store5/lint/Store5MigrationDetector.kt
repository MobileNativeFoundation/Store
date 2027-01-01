package org.mobilenativefoundation.store6.interop.store5.lint

import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.intellij.psi.PsiMethod
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.ULiteralExpression
import org.jetbrains.uast.skipParenthesizedExprDown

/** Reports calls of the Store 5 API and names what replaces them in Store 6. */
public class Store5MigrationDetector :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableMethodNames(): List<String> = REPLACEMENTS.map { it.function }.distinct()

    override fun visitMethodCall(
        context: JavaContext,
        node: UCallExpression,
        method: PsiMethod,
    ) {
        val replacement =
            REPLACEMENTS.firstOrNull { candidate ->
                candidate.function == method.name &&
                    context.evaluator.isMemberInSubClassOf(method, candidate.owner, false) &&
                    (!candidate.takesWriteRequest || method.takesWriteRequest())
            } ?: return
        val message = replacement.message { parameter -> booleanArgument(context, node, method, parameter) }
        context.report(replacement.issue, node, context.getCallLocation(node, false, false), message)
    }

    /** Reads a Boolean argument. Only a literal has a known value, because a variable can change. */
    private fun booleanArgument(
        context: JavaContext,
        node: UCallExpression,
        method: PsiMethod,
        parameter: String,
    ): BooleanArgument {
        val argument =
            context.evaluator
                .computeArgumentMapping(node, method)
                .entries
                .firstOrNull { it.value.name == parameter }
                ?.key ?: return BooleanArgument.OMITTED
        return when ((argument.skipParenthesizedExprDown() as? ULiteralExpression)?.value) {
            true -> BooleanArgument.TRUE
            false -> BooleanArgument.FALSE
            else -> BooleanArgument.UNKNOWN
        }
    }

    private enum class BooleanArgument { TRUE, FALSE, UNKNOWN, OMITTED }

    /**
     * One Store 5 function. [message] gets a function that reads a Boolean argument of the call by name.
     *
     * If [takesWriteRequest] is true, only a function whose first parameter holds a `StoreWriteRequest`
     * matches. An app can implement [owner] and add other functions with the same name.
     */
    private class Replacement(
        val issue: Issue,
        val owner: String,
        val function: String,
        val takesWriteRequest: Boolean,
        val message: ((String) -> BooleanArgument) -> String,
    )

    private fun PsiMethod.takesWriteRequest(): Boolean =
        parameterList.parameters
            .firstOrNull()
            ?.type
            ?.canonicalText
            .orEmpty()
            .contains("$STORE5.StoreWriteRequest")

    internal companion object {
        private const val STORE5 = "org.mobilenativefoundation.store.store5"
        private const val GUIDE = "https://store.mattramotar.dev/docs/store6/migration/from-store5"
        private const val PASS_TO_FETCHER =
            "Pass the fetch function to `fetcher { }` in the `store { }` block of Store 6"
        private const val PASS_TO_RESULT_FETCHER =
            "Pass the fetch function to `fetcherOfResult { }` in the `store { }` block of Store 6, " +
                "and return the `FetcherResult` of Store 6"
        private const val ADAPT_FETCHER = "To reuse this fetcher, adapt it with `asStore6Fetcher`"

        private val IMPLEMENTATION =
            Implementation(
                Store5MigrationDetector::class.java,
                Scope.JAVA_FILE_SCOPE,
            )

        /** Store 5 stores, fetchers, sources of truth and validators. */
        val BUILD: Issue =
            issue(
                id = "Store5Build",
                summary = "Store 5 store definition",
                explanation =
                    """
                    This call defines a Store 5 store or a part of one. In Store 6, the `store { }` \
                    function defines a store, and `mutationStore` defines one that also writes.
                    """,
            )

        /** Store 5 read requests and the `get` and `fresh` functions. */
        val READ: Issue =
            issue(
                id = "Store5Read",
                summary = "Store 5 read",
                explanation =
                    """
                    This call reads from a Store 5 store. In Store 6, `stream` and `get` take the key \
                    and a `Freshness` policy, and there is no request object.
                    """,
            )

        /** Writes through a Store 5 `MutableStore`. */
        val WRITE: Issue =
            issue(
                id = "Store5Write",
                summary = "Store 5 write",
                explanation =
                    """
                    This call writes through a Store 5 `MutableStore`. In Store 6, a `MutationStore` \
                    from `store6-mutations` saves the write with `mutate` and sends it with `drain`.
                    """,
            )

        val ISSUES: List<Issue> = listOf(BUILD, READ, WRITE)

        private val REPLACEMENTS: List<Replacement> =
            buildList {
                add(BUILD, "$STORE5.StoreBuilder.Companion", "from") {
                    "Define this store with the `store { }` function of Store 6"
                }
                add(BUILD, "$STORE5.MutableStoreBuilder.Companion", "from") {
                    "Define this store with the `mutationStore` function of `store6-mutations`"
                }
                add(BUILD, "$STORE5.Fetcher.Companion", "of") { "$PASS_TO_FETCHER. $ADAPT_FETCHER" }
                add(BUILD, "$STORE5.Fetcher.Companion", "withFallback") {
                    "$PASS_TO_FETCHER, and call the fallback in it. $ADAPT_FETCHER"
                }
                add(BUILD, "$STORE5.Fetcher.Companion", "ofResult") { "$PASS_TO_RESULT_FETCHER. $ADAPT_FETCHER" }
                add(BUILD, "$STORE5.Fetcher.Companion", "ofResultWithFallback") {
                    "$PASS_TO_RESULT_FETCHER. Call the fallback in it. $ADAPT_FETCHER"
                }
                for (function in listOf("ofFlow", "ofFlowWithFallback", "ofResultFlow", "ofResultFlowWithFallback")) {
                    add(BUILD, "$STORE5.Fetcher.Companion", function) {
                        "A Store 6 fetcher returns one value, not a `Flow`. For a series of values, use `store6-realtime`"
                    }
                }
                // The overload of `of` with a `Flow` reader is named `ofFlow` in the class file.
                for (function in listOf("of", "ofFlow")) {
                    add(BUILD, "$STORE5.SourceOfTruth.Companion", function) {
                        "Pass a Store 6 `SourceOfTruth` to `persistence` in the `store { }` block of Store 6. " +
                            "To reuse this one, adapt it with `asStore6SourceOfTruth`"
                    }
                }
                add(BUILD, "$STORE5.Validator.Companion", "by") {
                    "Store 6 has no validator for single values. To limit the age of a value, " +
                        "pass `Freshness.MaxAge` to `stream` or `get`. See $GUIDE"
                }

                add(READ, "$STORE5.StoreReadRequest.Companion", "cached") { argument ->
                    when (argument("refresh")) {
                        BooleanArgument.TRUE -> "In Store 6, call `invalidate(key)` and collect `stream(key)`"
                        BooleanArgument.FALSE -> "In Store 6, call `stream(key)` or `get(key)`"
                        else ->
                            "In Store 6, call `stream(key)` or `get(key)`. Where `refresh` is true, " +
                                "call `invalidate(key)` first"
                    }
                }
                add(READ, "$STORE5.StoreReadRequest.Companion", "fresh") { argument ->
                    when (argument("fallBackToSourceOfTruth")) {
                        BooleanArgument.TRUE -> STALE_IF_ERROR
                        BooleanArgument.FALSE, BooleanArgument.OMITTED -> MUST_BE_FRESH
                        BooleanArgument.UNKNOWN ->
                            "$MUST_BE_FRESH. Where `fallBackToSourceOfTruth` is true, call " +
                                "`invalidate(key)`, then `get(key, Freshness.StaleIfError)` instead"
                    }
                }
                add(READ, "$STORE5.StoreReadRequest.Companion", "freshWithFallBackToSourceOfTruth") { STALE_IF_ERROR }
                add(READ, "$STORE5.StoreReadRequest.Companion", "localOnly") {
                    "In Store 6, pass `Freshness.LocalOnly` to `stream` or `get`"
                }
                add(READ, "$STORE5.StoreReadRequest.Companion", "skipMemory") {
                    "Store 6 always reads through its memory, so this request has no replacement. " +
                        "See $GUIDE"
                }
                add(READ, "$STORE5.impl.extensions.StoreKt", "get") {
                    "In Store 6, call the `get` function of the store"
                }
                add(READ, "$STORE5.impl.extensions.StoreKt", "fresh") {
                    "In Store 6, call `get(key, Freshness.MustBeFresh)`"
                }

                add(WRITE, "$STORE5.Write", "write", takesWriteRequest = true) {
                    "In Store 6, save the write with `MutationStore.mutate`, then send it with `drain(key)`"
                }
                add(WRITE, "$STORE5.Write.Stream", "stream", takesWriteRequest = true) {
                    "In Store 6, call `MutationStore.mutate` for each write, then send it with `drain(key)`"
                }
            }

        // Without the invalidation, StaleIfError returns a value that is not stale and does not fetch.
        private const val STALE_IF_ERROR =
            "In Store 6, call `invalidate(key)`, then `get(key, Freshness.StaleIfError)`. " +
                "With the same policy, `stream` emits the stale value before the new one"
        private const val MUST_BE_FRESH = "In Store 6, pass `Freshness.MustBeFresh` to `stream` or `get`"

        private fun MutableList<Replacement>.add(
            issue: Issue,
            owner: String,
            function: String,
            takesWriteRequest: Boolean = false,
            message: ((String) -> BooleanArgument) -> String,
        ) {
            add(Replacement(issue, owner, function, takesWriteRequest, message))
        }

        private fun issue(
            id: String,
            summary: String,
            explanation: String,
        ): Issue =
            Issue.create(
                id = id,
                briefDescription = summary,
                explanation = explanation,
                category = Category.PRODUCTIVITY,
                priority = 3,
                // Store 5 and Store 6 work side by side, so a remaining call is not a defect. A build
                // that treats warnings as errors must not fail when it adds the interop artifact.
                severity = Severity.INFORMATIONAL,
                implementation = IMPLEMENTATION,
                moreInfo = GUIDE,
            )
    }
}
