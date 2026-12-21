# bom

`org.mobilenativefoundation.store:store6-bom` is a Maven BOM (packaging `pom`). Importing it as a
platform dependency pins every Store 6 artifact of the same release to one version, so you
align the modules you use without stating each version:

```kotlin
implementation(platform("org.mobilenativefoundation.store:store6-bom:6.0.0-alpha01"))
implementation("org.mobilenativefoundation.store:store6-core")
```

In a Kotlin Multiplatform `commonMain` source set, wrap the coordinate in
`project.dependencies.platform(...)`. The [quickstart](../docs/store6/quickstart.md#install) has
both forms and the list of artifacts the BOM covers.

The BOM has no API surface and declares no dependencies. It only constrains versions of the
artifacts that ship in the corresponding release, as listed in the artifact table in
[STABILITY.md](../STABILITY.md). An artifact joins the BOM in the release that first ships it.
