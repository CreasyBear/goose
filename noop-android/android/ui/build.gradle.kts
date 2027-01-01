import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

apply(plugin = "com.android.library")
apply(plugin = "org.jetbrains.kotlin.android")

extensions.configure<com.android.build.gradle.LibraryExtension> {
    namespace = "com.noop.ui"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
}

tasks.withType<KotlinCompile>().configureEach {
    kotlinOptions.jvmTarget = "17"
}

tasks.withType<Test>().configureEach {
    systemProperty("user.language", "en")
    systemProperty("user.country", "US")
    jvmArgs("-Duser.language=en", "-Duser.country=US")
}

dependencies {
    // Compose transitively requests an older, unverified lifecycle artifact in standalone builds.
    constraints {
        "implementation"("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    }
    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    "implementation"(composeBom)
    "implementation"(project(":design"))
    "implementation"(project(":readmodel"))
    "implementation"("androidx.compose.runtime:runtime")
    "implementation"("androidx.compose.foundation:foundation")
}
