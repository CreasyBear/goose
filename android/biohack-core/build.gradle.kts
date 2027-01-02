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
    // The parity and golden fixtures the tests read by path (D39-1): a fixture-only edit must invalidate the build cache.
    inputs.dir("../../Tools/parity_cases").withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    "testImplementation"("junit:junit:4.13.2")
}

// R6-01b-2: the clinical catalog's single source is noop-android/Tools/compounds.json (Swift compiles the same bytes in
// through tools/gen_compounds_swift.py). Copy only that file onto the classpath, under the package, so :app's merged Java
// resources hold it at a unique path.
tasks.named<Copy>("processResources") {
    from("../../Tools/compounds.json") { into("com/noop/biohack/pk") }
}
