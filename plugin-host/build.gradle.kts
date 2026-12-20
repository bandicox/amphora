plugins {
    id("amphora.android.library")
    id("amphora.android.publishing")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Runs game-source plugins (docs/research/17-PLUGIN-ARCHITECTURE.md) on top of
// :sdk's public API: discovery, certificate pinning, the host-side file broker,
// install orchestration and its own registry.json / installs.json / games.json.
android {
    namespace = "build.amphora.plugin.host"
    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}

dependencies {
    // The public API hands out :sdk types, plugin-api DTOs, StateFlow and suspend functions.
    api(project(":sdk"))
    api(project(":plugin-api"))
    api(libs.kotlinx.coroutines.android)
    implementation(project(":core"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    testRuntimeOnly(project(path = ":core", configuration = "hostNative"))

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
