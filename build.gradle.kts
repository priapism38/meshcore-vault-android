plugins {
    // Versions are declared here and applied in submodules via `apply false`.
    // Update these when upgrading the KMP or Android Gradle Plugin version.
    // Latest versions within Kotlin's documented, fully supported matrix.
    id("com.android.application") version "9.3.1" apply false
    id("com.android.kotlin.multiplatform.library") version "9.3.1" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.4.21" apply false
    // Only for parsing firmware-package manifests and the release index
    // (shared/firmware/): third-party JSON is hostile input and does not
    // get a hand-rolled parser.
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("com.google.devtools.ksp") version "2.3.14" apply false
}

// Reproducible-build hygiene (carried over from reticulum-mobile-app):
// archive tasks run with file timestamps zeroed and entries sorted so two
// builds of the same source tree produce byte-identical APKs.
allprojects {
    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
}
