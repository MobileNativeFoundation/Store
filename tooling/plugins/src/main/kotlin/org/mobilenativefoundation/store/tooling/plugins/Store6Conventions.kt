@file:Suppress("UnstableApiUsage")

package org.mobilenativefoundation.store.tooling.plugins

import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinMultiplatform
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar
import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension
import kotlinx.validation.ApiValidationExtension
import kotlinx.validation.ExperimentalBCVApi
import kotlinx.validation.KotlinApiBuildTask
import kotlinx.validation.KotlinApiCompareTask
import org.gradle.api.Project
import org.gradle.api.tasks.Copy
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTargetWithSimulatorTests
import org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget

/**
 * Conventions shared by every store6 library module (full and subset variants):
 * KMP + AGP KMP library + Android lint + vanniktech publishing + BCV(klib) + Dokka, explicitApi,
 * default hierarchy, jvmToolchain(11), test deps, simulator-device wiring, android defaults.
 * Subset modules declare their other targets AFTER this applies; the Android target comes from
 * the AGP KMP library plugin applied here, and target spellings must exactly match
 * Store6MultiplatformConventionPlugin's declarations.
 */
internal fun Project.configureStore6Module() {
    with(pluginManager) {
        apply("org.jetbrains.kotlin.multiplatform")
        apply("com.android.kotlin.multiplatform.library")
        // The KMP library plugin creates lint tasks only when this plugin is also applied.
        apply("com.android.lint")
        apply("com.vanniktech.maven.publish")
        apply("org.jetbrains.dokka")
        apply("org.jetbrains.kotlinx.binary-compatibility-validator")
        apply("org.jetbrains.kotlinx.kover")
    }

    // Kover's on-the-fly agent must not attach to the scheduled full mutations JVM
    // suite: Lincheck performs its own bytecode transformation (agent-conflict risk)
    // and that hosted lane already runs ~3h. Only store6-full-jvm.yml passes
    // -Pstore6.fullJvmSuite; every other lane keeps coverage instrumentation.
    if (providers.gradleProperty("store6.fullJvmSuite").isPresent) {
        extensions.configure<KoverProjectExtension> {
            currentProject {
                instrumentation {
                    disabledForTestTasks.add("jvmTest")
                }
            }
        }
    }

    extensions.configure<ApiValidationExtension> {
        @OptIn(ExperimentalBCVApi::class)
        klib {
            enabled = true
        }
    }

    tasks.configureEach {
        if (name.endsWith("ApiCheck")) {
            mustRunAfter("${name.removeSuffix("Check")}Dump")
        }
    }

    extensions.configure<KotlinMultiplatformExtension> {
        explicitApi()
        applyDefaultHierarchyTemplate()
        jvmToolchain(11)

        targets.withType<KotlinJvmTarget>().configureEach {
            compilerOptions {
                jvmDefault.set(JvmDefaultMode.DISABLE)
            }
        }

        targets.withType<KotlinMultiplatformAndroidLibraryTarget>().configureEach {
            // 36 (was 34): Room 2.8.x AAR metadata forces a modern compileSdk; kept uniform
            // across store6 modules. v5 modules intentionally stay on 34 (zero v5 change).
            compileSdk = 36
            minSdk = 24
            // AGP 9 writes compileSdk into the AAR metadata unless this is set, which would force
            // every consumer to compile against API 36. 1 declares no floor. Dependencies such as
            // room3 declare their own.
            aarMetadata { minCompileSdk = 1 }

            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_11)
                jvmDefault.set(JvmDefaultMode.DISABLE)
            }

            withHostTest {}
        }

        providers.gradleProperty("store6.iosSimulatorDevice").orNull?.let { device ->
            targets.withType<KotlinNativeTargetWithSimulatorTests>().configureEach {
                testRuns.configureEach {
                    deviceId = device
                }
            }
        }

        // The modules call experimental API of each other, which can change in a minor release. The
        // BOM makes Gradle pick one version for all of them in an app.
        sourceSets.matching { it.name == "commonMain" }.configureEach {
            dependencies {
                api(project.dependencies.platform(project(":bom")))
            }
        }

        // matching{} (not getByName): in the subset variant these source sets appear only
        // once the module declares its targets, after this plugin has applied.
        sourceSets.matching { it.name == "commonTest" }.configureEach {
            dependencies {
                implementation(kotlin("test"))
            }
        }

        sourceSets.matching { it.name == "jvmTest" }.configureEach {
            dependencies {
                implementation(kotlin("test-junit"))
            }
        }
    }

    configureAndroidApiValidation()
    configureDokka()

    val signingKeyPresent = providers.gradleProperty("signingInMemoryKey").isPresent
    extensions.configure<MavenPublishBaseExtension> {
        configure(
            KotlinMultiplatform(
                javadocJar = JavadocJar.Empty(),
                sourcesJar = SourcesJar.Sources(),
            ),
        )
        publishToMavenCentral()

        if (signingKeyPresent) {
            signAllPublications()
        }
    }
}

/**
 * Registers `androidApiBuild`, `androidApiCheck`, and `androidApiDump` and adds them to `apiCheck`
 * and `apiDump`. binary-compatibility-validator (0.18.2 included) creates these tasks only for an
 * Android compilation named `release`. The AGP KMP library plugin names its compilation `main`, so
 * without this function `api/android` is never compared with the compiled classes.
 */
private fun Project.configureAndroidApiValidation() {
    val dumpFile = "api/android/${project.name}.api"
    val androidTarget =
        extensions
            .getByType<KotlinMultiplatformExtension>()
            .targets
            .withType<KotlinMultiplatformAndroidLibraryTarget>()
            .single()

    val apiBuild =
        tasks.register<KotlinApiBuildTask>("androidApiBuild") {
            description = "Builds the Kotlin API dump of the Android main compilation."
            inputClassesDirs.from(androidTarget.compilations.named("main").map { it.output.classesDirs })
            runtimeClasspath.from(configurations.named("bcv-rt-jvm-cp-resolver"))
            outputApiFile.set(layout.buildDirectory.file(dumpFile))
        }
    val apiCheck =
        tasks.register<KotlinApiCompareTask>("androidApiCheck") {
            group = "verification"
            description = "Checks the Android public API against the committed dump."
            projectApiFile.set(layout.projectDirectory.file(dumpFile))
            generatedApiFile.set(apiBuild.flatMap { it.outputApiFile })
        }
    val apiDump =
        tasks.register<Copy>("androidApiDump") {
            group = "other"
            description = "Writes the Android public API dump."
            from(apiBuild.flatMap { it.outputApiFile })
            into(layout.projectDirectory.dir("api/android"))
        }

    tasks.named("apiCheck") { dependsOn(apiCheck) }
    tasks.named("apiDump") { dependsOn(apiDump) }
}
