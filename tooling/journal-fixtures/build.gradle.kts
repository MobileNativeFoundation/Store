// Writes the journals that ReleasedJournalUpgradeTest opens, with a published version of Store 6.
// It is a separate build so that the root build doesn't depend on a published version of Store 6.

plugins {
    kotlin("jvm") version libs.versions.baseKotlin
    application
}

val storeVersion: String =
    providers.gradleProperty("storeVersion").orNull
        ?: throw GradleException("Set -PstoreVersion to a published version of Store 6")
val journals = layout.projectDirectory.dir("../../mutations-sqldelight/src/jvmTest/resources/released-journals")

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.mobilenativefoundation.store:store6-mutations-sqldelight:$storeVersion")
    implementation("org.mobilenativefoundation.store:store6-sqldelight:$storeVersion")
    implementation(libs.sqldelight.sqlite.driver)
}

kotlin {
    sourceSets.main {
        kotlin.srcDir("../../mutations-sqldelight/src/jvmTest/kotlin")
        kotlin.include("WriteReleasedJournals.kt", "**/ReleasedJournalApp.kt")
    }
}

application {
    mainClass.set("org.mobilenativefoundation.store6.mutations.sqldelight.WriteReleasedJournalsKt")
}

tasks.named<JavaExec>("run") {
    argumentProviders.add {
        listOf(journals.file("$storeVersion.zip").asFile.path)
    }
}
