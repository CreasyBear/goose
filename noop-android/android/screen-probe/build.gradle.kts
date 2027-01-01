import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

apply(plugin = "com.android.library")
apply(plugin = "org.jetbrains.kotlin.android")

extensions.configure<com.android.build.gradle.LibraryExtension> {
    namespace = "com.noop.screenprobe"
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

// Android compilation always sees android.jar. Compile the actual decision and its immutable
// inputs as common Kotlin metadata too, with just the common stdlib on the source classpath.
val commonStdlib by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val metadataComposePlugin by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
dependencies {
    add(commonStdlib.name, "org.jetbrains.kotlin:kotlin-stdlib:1.9.24:all@jar")
    add(metadataComposePlugin.name, "androidx.compose.compiler:compiler:1.5.14")
}

val commonLibrary = layout.buildDirectory.dir("metadata/stdlib")
val unpackCommonStdlib by tasks.registering(Sync::class) {
    from({ zipTree(commonStdlib.singleFile) }) { include("commonMain/**") }
    into(commonLibrary)
}

val compileCommonMainKotlinMetadata by tasks.registering(JavaExec::class) {
    group = "build"
    description = "Compile the production journal controls without the Android SDK"
    dependsOn(unpackCommonStdlib)
    classpath(configurations.named("kotlinCompilerClasspath"))
    mainClass.set("org.jetbrains.kotlin.cli.metadata.K2MetadataCompiler")

    val sources = files(
        rootProject.file("readmodel/src/main/kotlin/com/noop/readmodel/JournalState.kt"),
        rootProject.file("ui/src/main/kotlin/com/noop/ui/JournalControls.kt"),
    )
    val destination = layout.buildDirectory.dir("metadata/journal")
    inputs.files(sources, metadataComposePlugin, commonLibrary)
    outputs.dir(destination)
    doFirst {
        args(
            "-Xmulti-platform", "-Xexpect-actual-linker",
            "-Xplugin=${metadataComposePlugin.singleFile.absolutePath}",
            "-classpath", commonLibrary.get().dir("commonMain").asFile.absolutePath,
            "-module-name", "journalControls",
            "-d", destination.get().asFile.absolutePath,
        )
        args(sources.files.map { it.absolutePath })
    }
}

tasks.named("check") { dependsOn(compileCommonMainKotlinMetadata) }
