// :biohack-core — the N-of-1 / biohacking analytics (trial protocol engine, block-bootstrap statistics, journal impact,
// pharmacokinetics, sailing telemetry, biomarker vault). Pure JVM on purpose: no Android, AndroidX, Compose, SQLite
// or org.json is on this module's classpath, so the compiler rejects any such import. Persistence and backup
// (`BiohackStore`) stay in `:app`.
//
// The Kotlin Gradle plugin is already on the build classpath through the root build file's
// `org.jetbrains.kotlin.android` declaration, so the JVM plugin is applied by id here with no version of its own.
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

apply(plugin = "org.jetbrains.kotlin.jvm")

configure<JavaPluginExtension> {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<KotlinCompile>().configureEach {
    kotlinOptions.jvmTarget = "17"
}

// Same locale pin as :app, so formatted-text assertions do not depend on the machine.
tasks.withType<Test>().configureEach {
    systemProperty("user.language", "en")
    systemProperty("user.country", "US")
    jvmArgs("-Duser.language=en", "-Duser.country=US")
}

dependencies {
    "testImplementation"("junit:junit:4.13.2")
}
