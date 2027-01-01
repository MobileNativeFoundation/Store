package org.mobilenativefoundation.store6.core

import kotlin.time.Duration

/**
 * A per-call policy describing how fresh a value must be before it is served.
 *
 * Each read is planned from resident availability, invalidation state, typed metadata, and this
 * policy. Concurrent requests for one key still share a single in-flight fetch even when their
 * policies differ.
 *
 * A fetch can run while the store saves a later write that the server accepted. The store drops the
 * answer of that fetch, because it can be older than the write. A read that still needs a fetched
 * value then fetches again. If a write overtakes that fetch too, the read serves the written value,
 * even if its policy would withhold it. If the written value is stale, a stream reports that and
 * fetches again.
 *
 * A minor release can add a policy. If your code reads one in a `when`, add an `else` branch.
 */
public sealed interface Freshness {
    /**
     * The default policy: serve a locally available value immediately. Invalidated values and
     * source-of-truth rows without freshness metadata are served as stale while one background
     * revalidation runs; fetch when no local value exists.
     */
    public data object CachedOrFetch : Freshness

    /**
     * Serve a locally available value only when it has known freshness metadata, has not been
     * invalidated, and its age does not exceed `notOlderThan`; otherwise withhold it and fetch a
     * fresh value. While a [Store.stream] is collected, it does this again each time its value gets
     * older than the bound. [Store.stream] describes when a stream accepts a value that is over the
     * bound. [Freshness] describes when a read serves a written value that this policy would
     * withhold.
     */
    public class MaxAge(
        /** The oldest a served value may be before a fetch is required. */
        public val notOlderThan: Duration,
    ) : Freshness

    /**
     * Never serve a cached value; block until a fresh fetch succeeds and fail when it does not. A
     * source-of-truth row without freshness metadata is also withheld. [Freshness] describes when a
     * read serves a written value that this policy would withhold.
     */
    public data object MustBeFresh : Freshness

    /**
     * Prefer fresh data after invalidation or when a local value has no freshness metadata, but
     * fall back to that stale value when the fetch fails. A local value with current known
     * metadata is served without fetching.
     */
    public data object StaleIfError : Freshness

    /**
     * Never invoke the fetcher; serve only locally available data and report
     * [StoreError.Missing] when none exists.
     *
     * On a memory miss, the configured source of truth is probed once, so a pre-existing persisted
     * row is locally available data. The builder still requires a fetcher, but LocalOnly never
     * invokes it.
     */
    public data object LocalOnly : Freshness
}
