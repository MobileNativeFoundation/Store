import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    id("org.mobilenativefoundation.store.store6.multiplatform.subset")
}

kotlin {
    android {
        namespace = "org.mobilenativefoundation.store6.interop.store5"
    }

    // The targets that Store 5 publishes. The subset plugin adds the Android target.
    jvm()
    iosX64()
    iosArm64()
    iosSimulatorArm64()
    linuxX64()
    js {
        nodejs()
    }
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        nodejs()
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                api(projects.core)
                api(libs.store5)
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(projects.testing)
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.turbine)
            }
        }
    }
}

dependencies {
    // Packages the checks as lint.jar in the Android artifact. The Android plugin accepts one jar here,
    // so the Kotlin standard library stays out.
    lintPublish(projects.store5InteropLint) { isTransitive = false }
}
