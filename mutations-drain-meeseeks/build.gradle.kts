plugins {
    id("org.mobilenativefoundation.store.store6.multiplatform.subset")
    // Versioned alias(libs.plugins.kotlin.serialization) fails: root buildscript already
    // classpaths libs.kotlin.serialization.plugin, so Gradle cannot check compatibility.
    id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin {
    // Meeseeks publishes Java 17 bytecode and a public inline API. Compiling against it
    // and running its classes require a Java 17 toolchain. Android compilation still targets
    // the repo-wide Java 11 through the Android compileOptions.
    jvmToolchain(17)

    androidTarget()
    jvm()
    iosX64()
    iosArm64()
    iosSimulatorArm64()
    js {
        nodejs()
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                api(projects.mutationsDrain)
                api(libs.meeseeks.runtime)
                implementation(libs.kotlinx.serialization.core)
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.turbine)
            }
        }
        val jvmTest by getting {
            dependencies {
                // Tests shut down the scheduler that Meeseeks creates.
                implementation(libs.quartz)
            }
        }
    }
}

android {
    namespace = "org.mobilenativefoundation.store6.mutations.drain.meeseeks"
}

tasks.named("jvmTest", org.jetbrains.kotlin.gradle.targets.jvm.tasks.KotlinJvmTest::class) {
    // Meeseeks keeps the row of every finished task, so the retention test cannot pass
    // (see mutations-drain-meeseeks/README.md, Finished tasks).
    // -Pstore6.meeseeksTaskRetention runs it.
    if (!providers.gradleProperty("store6.meeseeksTaskRetention").isPresent) {
        filter {
            excludeTestsMatching(
                "org.mobilenativefoundation.store6.mutations.drain.meeseeks" +
                    ".MeeseeksRecoveryIntegrationTest.terminalRowsRemainBounded",
            )
        }
    }
}
