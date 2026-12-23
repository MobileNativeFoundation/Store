plugins {
    id("org.mobilenativefoundation.store.store6.multiplatform")
}

kotlin {
    android {
        namespace = "org.mobilenativefoundation.store6.file"
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                api(projects.core)
                api(libs.kotlinx.io.core)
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
