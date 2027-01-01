// Root build file — declares plugin versions once; applied per-module in app/build.gradle.kts.
// Keep these versions aligned with the shared contract:
//   Android Gradle Plugin 8.x · Kotlin 1.9.x.
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
    // Strict golden-snapshot decoding (`GoldenSnapshotContract`): unknown keys and missing fields are errors, and
    // every enum is a real enum. Kept on the Kotlin train's own version so the compiler plugin always matches.
    id("org.jetbrains.kotlin.plugin.serialization") version "1.9.24" apply false
}
