// :readmodel — SDK-free pure-JVM read models, typed intents, LoadState, and opaque/stable identifiers (MetricId).
// Zero Android, AndroidX, Compose, SQLite, org.json, BLE, or host dependencies: the compiler enforces the wall.
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

apply(plugin = "org.jetbrains.kotlin.jvm")

configure<JavaPluginExtension> {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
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
    "testImplementation"("junit:junit:4.13.2")
}
