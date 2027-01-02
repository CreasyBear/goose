# Goose — Android Build & BLE Notes

Product overview, installation, hardware safety, and standard build commands live in [`docs/public/README.md`](../docs/public/README.md). The live Gradle module roster is [`settings.gradle.kts`](settings.gradle.kts), and pinned toolchain/dependency versions live in [`build.gradle.kts`](build.gradle.kts), [`app/build.gradle.kts`](app/build.gradle.kts), and [`gradle/wrapper/gradle-wrapper.properties`](gradle/wrapper/gradle-wrapper.properties).

This note records only Android-specific build, verification, and BLE quirks that are not obvious from grepping the build files.

## Architecture boundary

- Android (`io.github.creasybear.goose`, Android 8.0+ / `arm64-v8a`) is a Kotlin + Jetpack Compose + Glance shell around the shared Swift core (`../core/`), compiled to `libgoose_core.so` by [`swift-core/build-swift-core.sh`](swift-core/build-swift-core.sh) and bridged over JNI (`core/NoopCoreJNI`).
- Pure-JVM Kotlin modules in [`settings.gradle.kts`](settings.gradle.kts) carry no Android, Compose, or SQLite classpath so the compiler holds the purity boundary.
- Passing `-Pnoop.swiftCore=false` builds without compiling `libgoose_core.so` on hosts that lack the Swift Android SDK (the resulting APK is for Kotlin-only inspection, not a release build).

## Dependency locking & `verification-metadata.xml`

The resolved Android dependency graph is locked in `app/gradle.lockfile` and verified against `gradle/verification-metadata.xml`. Never bypass verification or hand-edit `gradle.lockfile`.

When changing a plugin, library, or BOM:

```bash
./gradlew :app:dependencies --write-locks --write-verification-metadata sha256
```

Review newly added checksums against the publisher before committing, and add `--no-build-cache --rerun-tasks` to unit test runs after switching branches so Gradle does not serve stale generated sources from another branch.

### Multi-OS `aapt2` quirk

`com.android.tools.build:aapt2` publishes separate classifier jars per host OS (`-linux.jar`, `-osx.jar`, `-windows.jar`), and Gradle resolves only the host's own classifier. Regenerating `gradle/verification-metadata.xml` on one OS drops the other OS's entry and breaks builds on that platform.

Keep all host classifier entries **additively** in `gradle/verification-metadata.xml` (sorted with classifier jars before `.pom`). When adding a missing OS classifier, verify its SHA-256 directly against Google's published Maven digest (`dl.google.com/dl/android/maven2/com/android/tools/build/aapt2/<version>/aapt2-<version>-<os>.jar.sha256`) — never copy the unverified digest out of a Gradle failure message.

## BLE & radio caveats

- **An emulator has no Bluetooth radio:** Compiles and JVM unit tests (`../scripts/check strap`, `../scripts/check unit`) prove framing, state machines, and send-policy refusals, not live radio behavior. Any GATT, bond handshake, live-HR, offload, ECG, or IMU transport change must be validated on a physical Android phone with a real WHOOP strap.
- **Serialize GATT operations:** Android's `BluetoothGatt` silently drops overlapping operations; every read/write/CCCD step must queue and wait for its callback on the dedicated GATT actor.
- **Hard-blocked & opt-in opcodes:** Single-owner send rules live in [`CommandSendPolicy.kt`](app/src/main/java/com/noop/protocol/CommandSendPolicy.kt). Destructive/DFU/reboot opcodes are unconditionally blocked; History ACK (`23`), persistent strap setting writes (`77`, `119`, `120`, `140`), Clasp ECG, and Raw IMU capture ship OFF by default.
- **Samsung One UI overnight sync:** Keeping the Bluetooth link alive while the screen is off requires **Settings → Apps → goose → Battery → Unrestricted** and leaving the silent foreground-service notification enabled.
