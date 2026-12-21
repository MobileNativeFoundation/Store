# Module core

Store 6 is in alpha. Its first release on Maven Central is 6.0.0-alpha01. Install
`org.mobilenativefoundation.store:store6-core` as the quickstart's Install section shows. This
reference describes the API as it stands on `store6`.

## Stability tier

`core` is on the stable track. Its API is not frozen until the beta01 freeze candidate.

The `org.mobilenativefoundation.store6.core.seam` package is a freeze candidate and is not frozen.
Its types are currently marked `@ExperimentalStoreApi`, so you must explicitly opt in to implement
a fetcher, source of truth, bookkeeper, clock, telemetry sink, or overlay.

Return to [Docs home](https://store.mobilenativefoundation.org/docs), or use the
[Store 6 overview](https://store.mobilenativefoundation.org/docs/store6/overview) for guides and
examples. Writing APIs are in the
[mutations reference](https://store.mobilenativefoundation.org/reference/mutations/index.html).
