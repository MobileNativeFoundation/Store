import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    id("org.mobilenativefoundation.store.store6.multiplatform.subset")
    alias(libs.plugins.kotlin.compose.compiler)
    alias(libs.plugins.jetbrains.compose)
}

// CMP 1.8.2 gates these pinned targets via project-local properties at task-graph time.
extra["org.jetbrains.compose.experimental.macos.enabled"] = true
extra["org.jetbrains.compose.experimental.jscanvas.enabled"] = true

val store6StabilityConfig =
    rootProject.layout.projectDirectory.file("compose/stability/store6-stability.conf")

composeCompiler {
    stabilityConfigurationFiles.add(store6StabilityConfig)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
    inputs.file(store6StabilityConfig).withPathSensitivity(PathSensitivity.RELATIVE)
}

// The JS KLIB contains the Skiko runtime. The Compose Gradle plugin takes that runtime from the Compose
// version it was built for, which is newer than the Compose libraries this module depends on.
configurations.matching { it.name == "COMPOSE_SKIKO_JS_WASM_RUNTIME" }.configureEach {
    resolutionStrategy.force("org.jetbrains.skiko:skiko-js-wasm-runtime:${libs.versions.skiko.get()}")
}

kotlin {
    android {
        namespace = "org.mobilenativefoundation.store6.devtools.compose"
    }

    jvm()
    iosX64()
    iosArm64()
    iosSimulatorArm64()
    macosArm64()
    js { nodejs() }
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs { browser() }

    sourceSets {
        val commonMain by getting {
            dependencies {
                api(projects.devtools)
                api(libs.jetbrains.compose.runtime)
                api(libs.jetbrains.compose.ui)
                implementation(libs.jetbrains.compose.foundation)
                implementation(libs.jetbrains.compose.material3)
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(projects.testing)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        val jvmTest by getting {
            dependencies {
                implementation(libs.jetbrains.compose.ui.test)
                implementation(compose.desktop.currentOs) {
                    version { strictly(libs.versions.jetbrainsCompose.get()) }
                }
            }
        }
    }
}
