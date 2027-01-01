plugins {
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.ksp)
    application
}

kotlin {
    jvmToolchain(11)
}

dependencies {
    implementation(projects.core)
    implementation(projects.room)
    implementation(libs.room3.runtime)
    implementation(libs.androidx.sqlite.bundled)
    ksp(libs.room3.compiler)
}

application { mainClass.set("org.mobilenativefoundation.store6.room.sample.MainKt") }
