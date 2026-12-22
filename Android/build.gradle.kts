plugins {
    alias(libs.plugins.android.application) apply false
    // Android's Gradle plugin compiles Kotlin itself; this only sets the version.
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
