// Root project: plugins are declared here and applied per-module.
// AGP 9.0's built-in Kotlin is opted out (android.builtInKotlin=false in
// gradle.properties) because KSP 2.2.x is incompatible with it, so the
// kotlin-android plugin is applied and pins KGP + compose plugin to 2.2.21.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.ksp) apply false
}
