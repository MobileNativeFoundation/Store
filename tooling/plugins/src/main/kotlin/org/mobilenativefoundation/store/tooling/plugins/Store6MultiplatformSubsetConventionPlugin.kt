package org.mobilenativefoundation.store.tooling.plugins

import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * Subset variant: identical store6 conventions, Android target only — the module's kotlin {}
 * block declares the rest of its subset of the canonical 12 (spellings must match the full
 * plugin). First consumer: room (Room 2.8.x has no js/wasmJs/mingwX64).
 */
class Store6MultiplatformSubsetConventionPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.configureStore6Module()
    }
}
