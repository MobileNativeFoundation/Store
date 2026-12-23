import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    alias(libs.plugins.kotlin.compose.compiler)
    alias(libs.plugins.jetbrains.compose)
}

kotlin {
    jvmToolchain(11)
    jvm()
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target: KotlinNativeTarget ->
        target.binaries.framework {
            baseName = "DrainCheck"
            isStatic = true
        }
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(projects.mutationsDrain)
                implementation(compose.runtime)
            }
        }
        iosMain.dependencies {
            implementation(compose.foundation)
            implementation(compose.material3)
        }
        val jvmTest by getting {
            dependencies { implementation(kotlin("test")) }
        }
    }
}
