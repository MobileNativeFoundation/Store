import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    id("org.jetbrains.kotlin.multiplatform")
}

kotlin {
    explicitApi()

    // Runs the tests on machines that can't build for Apple platforms.
    jvm()

    val xcf = XCFramework("Store6Kotlin")
    listOf(
        iosArm64(),
        iosSimulatorArm64(),
        iosX64(),
        macosArm64(),
    ).forEach { target ->
        target.binaries.framework {
            baseName = "Store6Kotlin"
            isStatic = true
            xcf.add(this)
        }
    }

    // Mirrors SQLDelight's linkSqlite() without applying its codegen/database plugin.
    targets.withType<KotlinNativeTarget>().configureEach {
        binaries.configureEach { linkerOpts("-lsqlite3") }
    }

    sourceSets {
        commonMain {
            dependencies {
                implementation(project(":core"))
                implementation(project(":mutations"))
                implementation(project(":sqldelight"))
                implementation(project(":mutations-sqldelight"))
            }
        }
        jvmMain {
            dependencies {
                implementation(libs.sqldelight.sqlite.driver)
            }
        }
        nativeMain {
            dependencies {
                implementation(libs.sqldelight.native.driver)
            }
        }
        commonTest {
            dependencies {
                implementation("org.jetbrains.kotlin:kotlin-test")
            }
        }
    }
}
