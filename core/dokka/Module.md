# Module store6-core

Store 6 is in alpha. Its first release on Maven Central is 6.0.0-alpha01. Install
`org.mobilenativefoundation.store:store6-core` as the quickstart's Install section shows.

## Stability tier

`store6-core` is on the stable track. Its API is not frozen until the beta01 freeze candidate.

To implement a fetcher, source of truth, bookkeeper, freshness validator, clock, or telemetry sink, opt
in to `@DelicateStoreApi`. Overlays, write handles, key events, and `StoreResults` in the
`org.mobilenativefoundation.store6.core.seam` package are marked `@ExperimentalStoreApi`, and their API
can change in any release.

Return to [Docs home](https://store.mobilenativefoundation.org/docs), or use the
[Store 6 overview](https://store.mobilenativefoundation.org/docs/store6/overview) for guides and
examples. Writing APIs are in the
[mutations reference](https://store.mobilenativefoundation.org/reference/store6-mutations/index.html).
