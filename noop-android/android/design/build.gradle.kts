import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

apply(plugin = "com.android.library")
apply(plugin = "org.jetbrains.kotlin.android")

extensions.configure<com.android.build.gradle.LibraryExtension> {
    namespace = "com.noop.design"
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
    // Keep standalone Compose clients on the same verified AndroidX and coroutines versions as :app.
    constraints {
        "api"("androidx.activity:activity-compose:1.9.0")
        "api"("androidx.activity:activity-ktx:1.9.0")
        "api"("androidx.annotation:annotation:1.8.0")
        "api"("androidx.arch.core:core-common:2.2.0")
        "api"("androidx.core:core:1.13.1")
        "api"("androidx.core:core-ktx:1.13.1")
        "api"("androidx.lifecycle:lifecycle-common-java8:2.8.3")
        "api"("androidx.lifecycle:lifecycle-process:2.8.3")
        "api"("androidx.lifecycle:lifecycle-runtime:2.8.3")
        "api"("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
        "api"("androidx.startup:startup-runtime:1.1.1")
        "api"("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
        "api"("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    }
    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    "implementation"(composeBom)
    "implementation"(project(":readmodel"))
    "implementation"("androidx.compose.runtime:runtime")
    "implementation"("androidx.compose.foundation:foundation")
    "implementation"("androidx.compose.ui:ui")
    "implementation"("androidx.compose.ui:ui-graphics")
    "implementation"("androidx.compose.material3:material3")
    "testImplementation"("junit:junit:4.13.2")
}
