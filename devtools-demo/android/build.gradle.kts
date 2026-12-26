plugins {
    id("com.android.application")
    alias(libs.plugins.kotlin.compose.compiler)
}

kotlin { jvmToolchain(11) }

android {
    namespace = "org.mobilenativefoundation.store6.devtoolsdemo"
    compileSdk = 36
    defaultConfig {
        applicationId = "org.mobilenativefoundation.store6.devtoolsdemo"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(projects.devtoolsDemo)
    // Direct coordinate by design: unpublished demo, catalog untouched.
    implementation("androidx.activity:activity-compose:1.10.1")
}
