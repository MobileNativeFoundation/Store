import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("com.android.lint")
}

kotlin {
    explicitApi()
    applyDefaultHierarchyTemplate()

    android {
        namespace = "org.mobilenativefoundation.store6.extensionprobe"
        compileSdk = 34
        minSdk = 24

        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }

        withHostTest {}
    }
    jvm()

    iosX64()
    iosArm64()
    iosSimulatorArm64()
    macosArm64()
    watchosArm64()
    tvosArm64()

    linuxX64()
    mingwX64()

    js {
        nodejs()
    }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        nodejs()
    }

    jvmToolchain(11)

    sourceSets {
        val commonMain by getting {
            dependencies {
                api(projects.core)
                api(kotlin("test"))
                api(libs.kotlinx.coroutines.test)
                api(libs.turbine)
            }
        }

        val jvmMain by getting {
            dependencies {
                api(kotlin("test-junit"))
            }
        }

        val androidMain by getting {
            dependencies {
                api(kotlin("test-junit"))
            }
        }
    }
}
