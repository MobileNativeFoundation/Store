plugins {
    id("com.android.application")
}

kotlin { jvmToolchain(11) }

android {
    namespace = "org.mobilenativefoundation.store6.mutations.crashtest"
    compileSdk = 36
    defaultConfig {
        applicationId = "org.mobilenativefoundation.store6.mutations.crashtest"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions.managedDevices.localDevices.create("ciDevice") {
        device = "Pixel 2"
        apiLevel = 30
        systemImageSource = "aosp-atd"
        // The 32 bit image has a preview license, which CI has not accepted.
        require64Bit = true
    }
}

dependencies {
    implementation(projects.mutationsCrashTest)
    implementation(libs.kotlinx.coroutines.android)
    // Direct coordinate by design: unpublished app, catalog untouched.
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation(kotlin("test-junit"))
}
