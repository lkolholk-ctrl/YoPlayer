plugins {
    // Pin the Kotlin Gradle plugin version for subprojects (the :yandex
    // module requests it via this alias). Without this line Gradle fails
    // resolving it in :yandex: the plugin jar is already on the classpath
    // (via compose.compiler/ksp) with an unknown version, so the version
    // from the catalog cannot be checked.
    alias(libs.plugins.jetbrains.kotlin.android) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.dagger.hilt.android) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.baselineprofile) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
