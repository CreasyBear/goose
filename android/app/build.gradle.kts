import com.android.build.api.variant.ResValue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val isStagingRelease = project.hasProperty("stagingRelease")
val forkMinify = (project.findProperty("noop.minify") as String?)?.toBoolean() ?: true
val requestedReleaseBuild = gradle.startParameter.taskNames.any {
    it.contains("Release", ignoreCase = true)
}

// Fork (DX23876): WHICH BUILD this is, not just which version. `versionName` is the release train and
// `versionCode` was 1 on every build ever made, so two testing APKs a week apart are indistinguishable:
// a tester's strap log read "13.0.0 (full) build 1" whether or not it carried the fix the report was
// about, and the only way to tell was to ask (#47). The stamp is an OPAQUE string the app never parses
// — whoever builds decides what identifies the build, and CI passes the commit and the date.
//
// Release builds with no stamp given fall back to the checkout's own commit, with `+changes` when the
// tree is not clean, because a stamp naming a commit the binary was not built from is worse than none.
// Debug builds are NOT stamped from git: HEAD moves with every commit, which would rewrite BuildConfig
// and recompile the UI files that read it on each local build. They already say `-debug` in the version.
val forkBuildStamp: String = run {
    // The value reaches generated Java source as a literal, so it is reduced to characters that cannot
    // end the string or start an escape. A stamp is an identifier, not free text.
    fun clean(s: String) = s.trim().filter { it.isLetterOrDigit() || it in " .:+_-" }.take(60)
    val given = (project.findProperty("noop.buildStamp") as String?) ?: System.getenv("NOOP_BUILD_STAMP")
    given?.let(::clean)?.takeIf { it.isNotEmpty() }?.let { return@run it }
    if (!requestedReleaseBuild) return@run ""
    fun git(vararg args: String): String? = runCatching {
        val p = ProcessBuilder(listOf("git", *args))
            .directory(rootProject.projectDir).redirectErrorStream(true).start()
        if (!p.waitFor(10, TimeUnit.SECONDS)) { p.destroyForcibly(); return@runCatching null }
        val out = p.inputStream.bufferedReader().readText().trim()
        if (p.exitValue() == 0) out else null
    }.getOrNull()
    val sha = git("rev-parse", "--short=7", "HEAD") ?: return@run ""
    val clean = runCatching {
        val p = ProcessBuilder("git", "diff-index", "--quiet", "HEAD", "--")
            .directory(rootProject.projectDir).start()
        if (!p.waitFor(10, TimeUnit.SECONDS)) { p.destroyForcibly(); false } else p.exitValue() == 0
    }.getOrDefault(false)
    if (clean) sha else "$sha+changes"
}

android {
    namespace = "com.noop"
    compileSdk = 36

    defaultConfig {
        // Divergence from the pin (wo-identity): our own id, installs beside the official app and upstream NOOP (io.github.dx23876.noop).
        applicationId = "io.github.creasybear.goose"
        minSdk = 26
        targetSdk = 34
        // goose's own release train, apart from the Apple app's MARKETING_VERSION in project.yml; versionCode is
        // Android's own counter (Android plan D11) and moves with every release.
        versionCode = 12
        versionName = "0.3.1"
        // Read through `BuildIdentity`, never directly: the strap log and the UI footer have to name the
        // same build, and two readouts of one fact that can be composed separately are how they stop doing so.
        buildConfigField("String", "BUILD_STAMP", "\"$forkBuildStamp\"")

        // The Swift core is arm64-only; other ABIs' AAR libraries would be dead weight. R5-08 release packaging.
        ndk { abiFilters += "arm64-v8a" }
        // The 9 shipped app/core languages. AGP 8.5 has no `androidResources.localeFilters`; this is its equivalent.
        // Portuguese ships as `values-pt-rPT`, which a bare "pt" filter drops.
        resourceConfigurations += listOf("en", "de", "fr", "es", "pt", "pt-rPT", "pl", "it", "ru", "zh")

        testInstrumentationRunner = "com.noop.core.IsolatedStoreRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            // Fork (DX23876), Android plan D24: R8 and resource shrinking are on, 57 MB down to 41 MB. Upstream
            // shipped unminified because a minified build died right after the terms gate on a real device; the
            // cause was "CompositionLocal LocalLifecycleOwner not present", lifecycle-runtime-compose 2.8.2 beside
            // Compose UI 1.6 under R8, fixed by Lifecycle 2.8.3 (2026-10-26). With it the minified build went through
            // terms, onboarding, every Forge screen, pairing, backup, the strap log and every classic screen on an
            // emulator without a crash; real devices are the testers' (D9). `-Pnoop.minify=false` builds without it.
            isMinifyEnabled = forkMinify
            isShrinkResources = forkMinify
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Fork staging release: built with -PstagingRelease (the fork testing-build CI only), the
            // release APK gets its own id/name so it installs BESIDE both the official app and the
            // .debug staging build. A real release (no property) keeps the plain io.github.creasybear.goose id.
            if (isStagingRelease) {
                applicationIdSuffix = ".staging"
                versionNameSuffix = "-staging"
            }
        }
    }

    // Two clearly-distinct apps that install side-by-side:
    //   • full → "goose"           (io.github.creasybear.goose)  — the real app, starts empty, pair a strap.
    //   • demo → "goose Demo"       (io.github.creasybear.goose.demo) — the same app under its own name, the one the
    //                          gates compile. It starts empty too. The only sample data is the sample person, and only
    //                          sample mode shows it, so ENABLE_DEMO is off: no made-up history fills an empty store.
    // Build e.g. ./gradlew assembleFullRelease assembleDemoRelease.
    flavorDimensions += "tier"
    productFlavors {
        create("full") {
            dimension = "tier"
            buildConfigField("String", "TIER", "\"full\"")
            buildConfigField("boolean", "ENABLE_DEMO", "false")
        }
        create("demo") {
            dimension = "tier"
            applicationIdSuffix = ".demo"
            versionNameSuffix = "-demo"
            buildConfigField("String", "TIER", "\"demo\"")
            buildConfigField("boolean", "ENABLE_DEMO", "false")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        if (providers.gradleProperty("noop.composeReports").orNull == "true") {
            val destination = layout.buildDirectory.dir("compose-reports").get().asFile.absolutePath
            freeCompilerArgs += listOf(
                "-P", "plugin:androidx.compose.compiler.plugins.kotlin:reportsDestination=$destination",
                "-P", "plugin:androidx.compose.compiler.plugins.kotlin:metricsDestination=$destination",
            )
        }

        freeCompilerArgs += listOf(
            "-P",
            "plugin:androidx.compose.compiler.plugins.kotlin:strongSkipping=true",
            // D37 B4: immutable `:biohack-core` types the Compose compiler cannot infer (checked by ComposeStabilityConfTest).
            "-P",
            "plugin:androidx.compose.compiler.plugins.kotlin:stabilityConfigurationPath=" +
                file("compose-stability.conf").absolutePath,
        )
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Recycle Robolectric JVMs sequentially every 75 test classes so shared Compose
            // AndroidUiDispatcher/Choreographer/ShadowLooper state does not accumulate across ~1,000 classes.
            it.forkEvery = 75L
            it.maxParallelForks = 1
        }
    }

    lint {
        baseline = file("lint-baseline.xml")
        abortOnError = true
        error += setOf(
            "UnrememberedMutableState", "CoroutineCreationDuringComposition",
            "StateFlowValueCalledInComposition", "FlowOperatorInvokedInComposition",
            "ProduceStateDoesNotAssignValue", "RememberReturnType", "MutableCollectionMutableState",
        )
    }

    composeOptions {
        // Compose Compiler extension matched to Kotlin 1.9.24 (see the official
        // Compose-to-Kotlin compatibility map). Bumping Kotlin requires bumping this.
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

androidComponents.onVariants { variant ->
    variant.resValues.put(
        variant.makeResValueKey("string", "shortcut_target_package"),
        variant.applicationId.map { ResValue(it, "Target this installation's launcher activity") },
    )
}

// Fork (DX23876), Android plan D-5: the shared Swift core. Every build compiles Packages/NoopCoreJNI for arm64 with
// the Swift SDK for Android (android/swift-core/build-swift-core.sh, which names what it needs) and packs
// libgoose_core.so with the Swift runtime into the APK. `-Pnoop.swiftCore=false` leaves it out for a machine without
// the toolchain; analytics are unavailable in that build.
val forkSwiftCore = (findProperty("noop.swiftCore") as String?)?.toBoolean() ?: true
// A release without the core cannot open anyone's data: every person would land on "Your data can't be opened".
if (!forkSwiftCore && requestedReleaseBuild) {
    throw GradleException(
        "-Pnoop.swiftCore=false is for debug builds only: a release build must carry the shared Swift core " +
            "(libgoose_core.so). Build the core, or build a debug variant.",
    )
}
val forkSwiftCoreLibs = layout.buildDirectory.dir("swift-core/jniLibs")
val buildSwiftCore by tasks.registering(Exec::class) {
    description = "Builds the shared Swift core for Android into build/swift-core/jniLibs."
    onlyIf { forkSwiftCore }
    // The package sources and manifests, not their .build directories or isolated probe/local-access packages.
    inputs.files(fileTree(rootProject.file("../Packages")) {
        include("Package.swift", "Package.resolved", "Sources/**", "*/Sources/**")
        exclude(
            "NoopLocalAccess/**",
            "GoosePresentation/**",
            "ScreenProbe/**",
            "HostProbe/**",
            "**/.build/**",
        )
    }).withPropertyName("packages")
    inputs.dir(rootProject.file("swift-core")).withPropertyName("buildScripts")
    // NOOP_BENCH=1 compiles the goose.benchSnapshot latency op in (bench builds only), so it is part of the cache key.
    inputs.property("noopBench", providers.environmentVariable("NOOP_BENCH").orElse(""))
    outputs.dir(forkSwiftCoreLibs)
    commandLine("bash", rootProject.file("swift-core/build-swift-core.sh").path,
                forkSwiftCoreLibs.get().asFile.path)
}
// The Apple String Catalog split per language for the text the shared core writes itself (`CoreLocalization`):
// `core-l10n/<language>.l10n`, JSON `{"source key": "translation"}`, only the reviewed translations. Android picks the
// file of the wearer's language at start (`CoreShadow.installResources`).
val forkCoreLocalization = layout.buildDirectory.dir("generated/core-l10n")
val buildCoreLocalization by tasks.registering {
    description = "Splits the Apple String Catalogs per language for the shared Swift core on Android."
    val catalogs = listOf(rootProject.file("../Packages/StrandDesign/Sources/StrandDesign/Resources/Localizable.xcstrings"))
    inputs.files(catalogs).withPropertyName("catalogs")
    outputs.dir(forkCoreLocalization)
    doLast {
        val languages = mapOf("de" to "de", "fr" to "fr", "es" to "es", "pt-PT" to "pt", "pl" to "pl", "it" to "it",
                              "ru" to "ru", "zh-Hans" to "zh")
        val tables = languages.values.associateWith { sortedMapOf<String, String>() }
        @Suppress("UNCHECKED_CAST")
        for (catalog in catalogs) {
            val strings = (groovy.json.JsonSlurper().parse(catalog) as Map<String, Any?>)["strings"] as Map<String, Any?>
            for ((key, entry) in strings) {
                val localizations = (entry as? Map<String, Any?>)?.get("localizations") as? Map<String, Any?> ?: continue
                for ((apple, file) in languages) {
                    val unit = (localizations[apple] as? Map<String, Any?>)?.get("stringUnit") as? Map<String, Any?> ?: continue
                    val value = unit["value"] as? String ?: continue
                    if (unit["state"] == "new" || value.isEmpty()) continue
                    tables.getValue(file).putIfAbsent(key, value)
                }
            }
        }
        val dir = forkCoreLocalization.get().asFile.resolve("core-l10n").apply { deleteRecursively(); mkdirs() }
        // Not `.json`: the core's JSON assets are stored uncompressed, and these tables compress to a third.
        val json = groovy.json.JsonGenerator.Options().disableUnicodeEscaping().build()
        for ((file, table) in tables) dir.resolve("$file.l10n").writeText(json.toJson(table))
    }
}
// Debug builds carry the seven frozen golden snapshots (`spec/golden-snapshots/*.json`) as assets, so
// `GoldenFixtureLoader` can boot a screen from one with no strap, no database and no network. A release build gets
// none of them, and `GoldenFixtureLoader.isEnabled` is false there in any case.
android.sourceSets.getByName("debug").assets.srcDir(rootProject.file("../spec"))

// The sample person (`spec/sample-person.json`), the only sample data there is. Sample mode fills its stores from it
// (`CoreShadowHost.fillSample`), so every build carries this one file, a release too. Without it a build stops here.
val samplePerson = rootProject.file("../spec/sample-person.json")
val samplePersonAssets = layout.buildDirectory.dir("generated/sample-person")
val copySamplePerson by tasks.registering {
    description = "Copies the sample person into the main assets."
    inputs.file(samplePerson).withPropertyName("samplePerson").withPathSensitivity(PathSensitivity.NONE)
    outputs.dir(samplePersonAssets)
    doLast { samplePerson.copyTo(samplePersonAssets.get().asFile.resolve(samplePerson.name), overwrite = true) }
}
android.sourceSets.getByName("main").assets.srcDir(samplePersonAssets)
tasks.named("preBuild") { dependsOn(copySamplePerson) }

// Shared contract tests run identically on JVM (`test`) and arm64 emulator (`androidTest`).
android.sourceSets.getByName("test").java.srcDir("src/sharedTest/java")
android.sourceSets.getByName("androidTest").java.srcDir("src/sharedTest/java")
// The old dose journals of the core's own tests, so that a device test updates the same ones.
android.sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("../Packages/GooseBiohack/Tests/Fixtures"))

if (forkSwiftCore) {
    android.sourceSets.getByName("main").jniLibs.srcDir(forkSwiftCoreLibs)
    android.sourceSets.getByName("main").assets.srcDir(forkCoreLocalization)
    // The core's packaged resources as assets, straight from the package that owns them;
    // `CoreShadow.installResources` unpacks them for the core, which has no SwiftPM resource bundle on Android.
    android.sourceSets.getByName("main").assets.srcDir(rootProject.file("../Packages/WhoopProtocol/Sources/WhoopProtocol/Resources"))
    android.sourceSets.getByName("main").assets.srcDir(rootProject.file("../Packages/StrandCore/Sources/StrandCore/Resources"))
    android.androidResources.noCompress += "json"
    // Compressed in the APK and extracted at install: the download is about a third of the size (D24 measured
    // 31 MB), which matters for an app that is only ever sideloaded.
    android.packaging.jniLibs.useLegacyPackaging = true
    tasks.named("preBuild") { dependsOn(buildSwiftCore, buildCoreLocalization) }
}

// Include the budget history in the JVM test cache key: changing only the PR base can tighten a ceiling.
val gooseBudgetRevisions = providers.exec {
    workingDir(layout.projectDirectory)
    val base = providers.environmentVariable("GITHUB_BASE_REF").orNull?.takeIf { it.isNotBlank() }
    commandLine(listOf("git", "log", "--first-parent", "--no-renames", "--diff-filter=AM", "--format=%H", "HEAD") +
        listOfNotNull(base?.let { "refs/remotes/origin/$it" }) + listOf("--", "src/test/resources/goose-ui-discipline.tsv"))
}.standardOutput.asText

// Fork (DX23876): unit tests run in English wherever they run. Several assert formatted text ("8.6",
// "13 Jan") and passed only on runners whose locale happened to be English.
tasks.withType<Test>().configureEach {
    providers.environmentVariable("NOOP_DOSE_GOLDENS").orNull?.let { mode ->
        environment("NOOP_DOSE_GOLDENS", mode)
        outputs.upToDateWhen { false }
    }
    providers.environmentVariable("GOOSE_WRITE_AUDIO_PARITY").orNull?.let { mode ->
        environment("GOOSE_WRITE_AUDIO_PARITY", mode)
        outputs.upToDateWhen { false }
    }
    providers.environmentVariable("GOOSE_WRITE_TODAY_CORE_INPUTS").orNull?.let { mode ->
        environment("GOOSE_WRITE_TODAY_CORE_INPUTS", mode)
        outputs.upToDateWhen { false }
    }
    systemProperty("user.language", "en")
    systemProperty("user.country", "US")
    inputs.files(fileTree("src/main/java/com/noop/ui/goose") { include("**/*.kt") })
        .withPropertyName("gooseUiSources").withPathSensitivity(PathSensitivity.RELATIVE)
    // Parity fixtures the JVM tests read at runtime: without these, editing only a fixture leaves the task UP-TO-DATE.
    inputs.file(rootProject.file("../spec/design-tokens.json"))
        .withPropertyName("designTokenContract").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(rootProject.file("../Tools/parity_cases/design"))
        .withPropertyName("designParityCases").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(rootProject.file("../Tools/parity_cases/audio"))
        .withPropertyName("audioParityCases").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(rootProject.file("../Tools/parity_cases/goose_ui")).withPropertyName("gooseUiParityCases").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("compose-stability.conf").withPropertyName("composeStabilityConf").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("../Tools/compounds.json"))
        .withPropertyName("compoundCatalog").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("gooseBudgetRevisions", gooseBudgetRevisions)
    doFirst { systemProperty("noop.gooseBudgetRevisions", gooseBudgetRevisions.get()) }
    systemProperty("noop.mainJavaRoot", layout.projectDirectory.dir("src/main/java").asFile.absolutePath)
    jvmArgs("-Duser.language=en", "-Duser.country=US")
}

// D33 F3: the demo debug APK carries `Tools/compounds.json` byte for byte at the path `PkCompoundCatalogJson` loads it from
// (`BundledCompoundCatalogTest` decodes the same bytes). Run after `assembleDemoDebug`; it never builds the APK itself.
val verifyDemoDebugApkCompoundCatalog by tasks.registering {
    // Safe in one invocation with the build (`:app:assembleDemoDebug :app:verifyDemoDebugApkCompoundCatalog`).
    mustRunAfter("assembleDemoDebug")
    val apkDir = layout.buildDirectory.dir("outputs/apk/demo/debug")
    val catalog = rootProject.file("../Tools/compounds.json")
    inputs.file(catalog)
    doLast {
        val apks = apkDir.get().asFile.listFiles { f -> f.name.endsWith(".apk") }.orEmpty()
        check(apks.isNotEmpty()) { "no demo debug APK under ${apkDir.get().asFile}: run :app:assembleDemoDebug first" }
        val expected = catalog.readBytes()
        for (apk in apks) {
            ZipFile(apk).use { zip ->
                val entry = checkNotNull(zip.getEntry("com/noop/biohack/pk/compounds.json")) { "${apk.name} lacks compounds.json" }
                val packaged = zip.getInputStream(entry).use { it.readBytes() }
                check(packaged.contentEquals(expected)) { "${apk.name}: packaged compounds.json differs from Tools/compounds.json" }
                logger.lifecycle("${apk.name}: com/noop/biohack/pk/compounds.json ${packaged.size} B, identical to Tools/compounds.json")
            }
        }
    }
}

// Resolve every external module to the exact version recorded in app/gradle.lockfile. Direct
// dependencies are already pinned below; this also freezes the transitive graph selected through
// AndroidX POMs and the Compose BOM. Update intentionally with `./gradlew :app:dependencies
// --write-locks` and review the lockfile diff alongside the dependency declaration change (#658).
dependencyLocking {
    lockAllConfigurations()
}

configurations.configureEach {
    withDependencies {
        check(none { it.group == "androidx.navigation" && it.name == "navigation-compose" }) {
            "GooseRoot owns navigation. Remove the navigation-compose dependency."
        }
    }
}

dependencies {
    // --- Pure-JVM modules of this build: no Android on their classpath, so their boundaries are the compiler's. ---
    implementation(project(":biohack-core"))
    implementation(project(":mg-core"))
    implementation(project(":readmodel"))

    // --- Shared Design B primitives, screen renderers, and typed core bridge (D5 module walls; :screen-probe is Gate-only). ---
    implementation(project(":design"))
    implementation(project(":ui"))
    implementation(project(":core-bridge"))
    implementation(project(":data"))

    // --- Physical BLE modules (strictly acyclic DAG; RC-H4 Wave 2). ---
    implementation(project(":ble-clock"))
    implementation(project(":ble-gatt"))
    implementation(project(":ble-os"))
    implementation(project(":ble-native"))
    implementation(project(":ble-link"))
    implementation(project(":ble-offload"))
    implementation(project(":ble-control"))

    // --- Compose (BOM pins all Compose artifact versions in lockstep) ---
    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // --- Home-screen widget (1.1.x: last line compatible with compileSdk 34) ---
    implementation("androidx.glance:glance-appwidget:1.1.1")
    // Glance's own POM pins work-runtime 2.7.1 (Oct 2021) — pre-Android-14. Pin a current one
    // explicitly so the widget scheduler runs on a WorkManager that's maintained for targetSdk 34.
    // (2.10+ needs compileSdk 35; 2.9.x is the ceiling for this module.)
    implementation("androidx.work:work-runtime-ktx:2.9.0")

    // --- Activity / lifecycle / navigation ---
    implementation("androidx.core:core-ktx:1.13.1")
    // Installs src/main/baseline-prof.txt (cold start, Today, Sleep, Strain, Doses, Goals, Healthspan) at sideload.
    implementation("androidx.profileinstaller:profileinstaller:1.3.1")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.3") // collectAsStateWithLifecycle

    // --- Coroutines ---
    // The golden-snapshot contract only. Everything else on the wire stays on the hand-rolled org.json codecs.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // StorePort dispatches typed Swift operations. WorkManager still uses Room for its own queue.
    constraints {
        implementation("androidx.room:room-runtime:2.6.1")
        implementation("androidx.room:room-ktx:2.6.1")
        implementation("androidx.sqlite:sqlite-framework:2.4.0")
    }

    // --- AI Coach (opt-in, bring-your-own-key). HTTP client + Keystore-backed key storage. ---
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // --- Health Connect (optional native Android import of steps/HR/HRV/sleep/etc.) ---
    // Pinned to alpha07: alpha11+ require compileSdk 35; this module is compileSdk 34.
    implementation("androidx.health.connect:connect-client:1.1.0-alpha07")
    // The food log's barcode scanner (decision 2026-11-08): CameraX frames decoded on the phone by ZXing
    // (Apache 2.0). Not Google ML Kit, which reports usage to Google.
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
    implementation("com.google.zxing:core:3.5.3")
    // CameraX hands back Guava's ListenableFuture. Guava 31.1-android is already on the runtime classpath
    // (through CameraX); the compiler needs to see the same version.
    compileOnly("com.google.guava:guava:31.1-android")
    // Reading a nutrition label from a photo on the phone (Tesseract 5, Apache 2.0); the fast German and
    // English models ship in assets/tessdata (tesseract-ocr/tessdata_fast, Apache 2.0).
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.8.0")

    // --- Unit / instrumentation tests ---
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("org.json:json:20240303") // real org.json for JVM unit tests (android.jar ships throwing stubs)
    testImplementation("net.sf.kxml:kxml2:2.3.0") // real XmlPullParser for JVM tests (android.util.Xml is a throwing stub)
    testImplementation("org.xerial:sqlite-jdbc:3.41.2.2") // execute DAO aggregate SQL in plain-JVM tests
    testImplementation("org.robolectric:robolectric:4.13") // run the real Room open/migration in Linux CI (#1803)
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // Keep the Kotlin metadata module in the instrumentation runtime's lock. Without an explicit edge AGP's
    // tested-app graph resolves it only during APK assembly, after the dependency-report graph omitted it.
    androidTestRuntimeOnly("org.jetbrains.kotlin:kotlin-stdlib-common:1.9.24")

    // --- Compose tooling (debug-only) ---
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
