import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

apply(plugin = "com.android.library")
apply(plugin = "org.jetbrains.kotlin.android")

extensions.configure<com.android.build.gradle.LibraryExtension> {
    namespace = "com.noop.bleoffload"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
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
    "implementation"(project(":ble-clock"))
    "implementation"(project(":ble-gatt"))
    "implementation"(project(":ble-link"))
    "implementation"(project(":ble-native"))
    "implementation"("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    "implementation"("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    "testImplementation"("junit:junit:4.13.2")
    "testImplementation"("org.robolectric:robolectric:4.13")
    "testImplementation"("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
