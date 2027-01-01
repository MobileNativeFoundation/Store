plugins {
    `java-platform`
    id("com.vanniktech.maven.publish.base")
}

// Publication coordinates come from gradle properties (GROUP, POM_ARTIFACT_ID,
// VERSION_NAME), matching every other store6 module. Project constraints are spelled
// out as coordinates for the same reason: the library modules leave project.group /
// project.version at their Gradle defaults and only the publisher maps them onto the
// property values, so a project("") constraint here would publish the wrong version.
// VERSION_NAME lives only in the root gradle.properties, so the constraint versions
// below and every module's publication coordinates resolve the same single value.

dependencies {
    constraints {
        val version = providers.gradleProperty("VERSION_NAME").get()
        val group = providers.gradleProperty("GROUP").get()

        api("$group:store6-core:$version")
        api("$group:store6-testing:$version")
        api("$group:store6-sqldelight:$version")
        api("$group:store6-room:$version")
        api("$group:store6-compose:$version")
        api("$group:store6-graphql:$version")
        api("$group:store6-realtime:$version")
        api("$group:store6-mutations:$version")
        api("$group:store6-mutations-testing:$version")
        api("$group:store6-mutations-sqldelight:$version")
        api("$group:store6-paging-androidx:$version")
        api("$group:store6-opentelemetry:$version")
        api("$group:store6-ktor:$version")
        api("$group:store6-file:$version")
        api("$group:store6-mutations-conflicts:$version")
        api("$group:store6-devtools:$version")
        api("$group:store6-devtools-inspector:$version")
        api("$group:store6-mutations-drain:$version")
        api("$group:store6-mutations-drain-meeseeks:$version")
        api("$group:store6-store5-interop:$version")
        api("$group:store6-store5-interop-mutations:$version")
    }
}

configure<com.vanniktech.maven.publish.MavenPublishBaseExtension> {
    configure(com.vanniktech.maven.publish.JavaPlatform())
    publishToMavenCentral()

    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }

    pomFromGradleProperties()
}
