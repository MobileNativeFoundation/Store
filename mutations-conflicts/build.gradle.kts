plugins {
    id("org.mobilenativefoundation.store.store6.multiplatform")
}

kotlin {
    android {
        namespace = "org.mobilenativefoundation.store6.mutations.conflicts"
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                api(projects.mutations)
            }
        }

        val commonTest by getting {
            dependencies {
                implementation(projects.testing)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
