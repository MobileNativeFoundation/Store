# Module store6-mutations

Store 6 is in alpha. Its first release on Maven Central is 6.0.0-alpha01. Install
`org.mobilenativefoundation.store:store6-mutations` as the quickstart's Install section shows.

## Stability tier

`store6-mutations` is a separate artifact on the stable track. Its API is not frozen until the beta01
freeze candidate. Writing your own journal storage stays experimental: `MutationJournalTransaction` and
the record types are marked `@ExperimentalStoreApi` and can change in any release.

## Durable acknowledgement

After the server returns an acknowledgement, Store records the receipt, any pending alias or
tombstone, and the `ACKED` phase in one journal transaction. Only after that commit does Store adopt
the result, apply effects, and finalize retirement.

If the server accepts a push before the local acknowledgement transaction commits, replay can send
the same immutable generation with the same idempotency key again, so endpoints must be idempotent
or keyed by mutation identity. Once `ACKED` is durable, recovery can repeat adoption, effects, or
retirement, but it never calls `push` again for that generation.

To save the accepted value, its metadata, and the journal's record that adoption is done in one
transaction, construct `SqlDelightSourceOfTruth`, `SqlDelightBookkeeper`, and
`SqlDelightMutationJournalStorage` with the same `SqlDriver` object. Adoption then does not repeat
after that transaction commits. If you call `requireAtomicAcknowledgement()` on the builder,
`mutationStore` throws `IllegalArgumentException` for any other configuration.

Return to [Docs home](https://store.mobilenativefoundation.org/docs), or use the
[Store 6 overview](https://store.mobilenativefoundation.org/docs/store6/overview) for guides and
examples. Read APIs are in the
[core reference](https://store.mobilenativefoundation.org/reference/store6-core/index.html).
