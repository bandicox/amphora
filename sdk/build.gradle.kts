plugins {
    id("amphora.android.library")
    id("amphora.android.publishing")
    id("amphora.android.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "build.amphora.sdk"
    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}

tasks.withType<Test>().configureEach {
    System.getProperty("amphora.pbt.seed")?.let { systemProperty("amphora.pbt.seed", it) }
}

dependencies {
    // The public API is StateFlow and suspend functions: hosts compile against coroutines.
    api(libs.kotlinx.coroutines.android)
    implementation(project(":ui"))
    implementation(project(":core"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    // Production extraction runs in amphora-core (Rust); tukaani.xz stays test-only for building .tar.xz fixtures.
    testImplementation(libs.tukaani.xz)
    // The host build of libamphora_core and desktop JNA, so JVM tests call real Rust.
    testRuntimeOnly(project(path = ":core", configuration = "hostNative"))

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
