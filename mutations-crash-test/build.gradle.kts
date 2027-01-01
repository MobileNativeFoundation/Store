import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
}

kotlin {
    jvmToolchain(11)
    android {
        // The :mutations-crash-test-android application owns the unsuffixed namespace.
        namespace = "org.mobilenativefoundation.store6.mutations.crashtest.shared"
        compileSdk = 36
        minSdk = 24

        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }
    jvm()
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "CrashTest"
            isStatic = true
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(projects.mutationsSqldelight)
            implementation(projects.sqldelight)
            implementation(libs.kotlinx.coroutines.core)
            api(libs.sqldelight.runtime)
        }
        androidMain.dependencies {
            implementation(libs.sqldelight.android.driver)
        }
        iosMain.dependencies {
            implementation(libs.sqldelight.native.driver)
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.sqldelight.sqlite.driver)
        }
    }
}
