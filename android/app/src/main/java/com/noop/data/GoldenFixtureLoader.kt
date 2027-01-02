package com.noop.data

import android.content.Context
import android.content.Intent
import com.noop.BuildConfig
import java.io.File

/**
 * Boots the data layer from one of the frozen golden snapshots instead of the phone's stores, so a screen can be
 * rendered, screenshotted and compared without a strap, a database or a network.
 *
 * It is a read-only side door with three locks:
 *   1. **Debug builds only.** [isEnabled] is false in a release build, whatever the intent says.
 *   2. **No writes and no hardware.** Loading a fixture opens no store, starts no BLE scan and makes no request; it
 *      reads one file (or one asset) and decodes it through [GoldenSnapshotContract].
 *   3. **No clock.** The snapshot carries its own `capturedAtUtcIso`, `timeZoneId` and `biologicalDay`; nothing here
 *      reads the device's.
 *
 * Launch it with the debug intent extra:
 * `adb shell am start -n <pkg>/com.noop.ui.GoldenFixtureActivity --es goose.golden_fixture 05_late_night_0215_log`
 * (its own `:golden_fixture` process; see [GoldenFixtureBoot]).
 */
object GoldenFixtureLoader {
    /** The intent extra a debug launch carries: a fixture id, or a path to a `.json` file. */
    const val INTENT_EXTRA = "goose.golden_fixture"

    /** Where the seven frozen legacy v3 fixtures ship inside the APK. */
    const val ASSET_DIRECTORY = "golden-snapshots"

    /** Where the nine schemaVersion = 4 fixtures (`00..08`) ship inside the APK. */
    const val ASSET_DIRECTORY_V4 = "golden-snapshots/v4"

    /** The seven legacy v3 ids `spec/golden-snapshots/` holds, in fixture order. */
    val fixtureIds: List<String> = listOf(
        "00_zero_compounds",
        "01_twelve_simultaneous_multi_route",
        "02_sparse_90d_gaps_missing_spo2",
        "03_dst_transition_week",
        "04_uncalibrated_night2_baseline",
        "05_late_night_0215_log",
        // An alcohol day modelled on a named body (92 kg, male): the file records that body in `bodyWeightKg` and
        // `bodySex`, which no other fixture carries. Nothing here reads them - this process draws the numbers the
        // Swift Core already wrote - but a reader can see which wearer the ethanol rows belong to.
        "06_alcohol_with_body",
    )

    /** The nine schemaVersion = 4 fixture ids under `spec/golden-snapshots/v4/`, including `07` and `08`. */
    val fixtureIdsV4: List<String> = fixtureIds + listOf(
        "07_dense_mixed_models",
        "08_channel_overflow_18c",
    )

    /** Fixtures that carry explicit modeled body metrics (`bodyWeightKg`, `bodySex`). */
    val bodyMetricFixtureIdsV4: Set<String> = setOf(
        "06_alcohol_with_body",
        "07_dense_mixed_models",
        "08_channel_overflow_18c",
    )

    /** A release build never boots from a fixture, however it was launched. */
    val isEnabled: Boolean get() = BuildConfig.DEBUG

    /** The fixture named by [intent], or null when none was asked for (or this is not a debug build). */
    fun requestedFixture(intent: Intent?): String? {
        if (!isEnabled) return null
        val raw = intent?.getStringExtra(INTENT_EXTRA)?.trim().orEmpty()
        return raw.ifEmpty { null }
    }

    /** The decoded snapshot, or null when nothing was asked for. Throws when the named fixture cannot be read. */
    fun load(context: Context, intent: Intent?): GoldenSnapshot? =
        requestedFixture(intent)?.let { load(context, it) }

    /**
     * [idOrPath] is either one of [fixtureIds] (read from the APK's assets) or the path of a `.json` file (useful on a
     * developer's machine and in the instrumented tests, which push a file).
     */
    fun load(context: Context, idOrPath: String): GoldenSnapshot {
        check(isEnabled) { "golden fixtures are debug-only" }
        return GoldenSnapshotContract.decode(read(context, idOrPath))
    }

    /** The raw JSON, from the APK's assets for an id and from disk for a path. */
    fun read(context: Context, idOrPath: String): String {
        check(isEnabled) { "golden fixtures are debug-only" }
        if (isPath(idOrPath)) return readFile(idOrPath)
        return context.assets.open(assetPath(idOrPath)).use { it.readBytes().decodeToString() }
    }

    /** True when the argument names a file rather than one of the packaged [fixtureIds]. */
    fun isPath(idOrPath: String): Boolean = idOrPath.endsWith(".json") && idOrPath.contains('/')

    /** The asset this fixture id ships at; throws for an id that is not one of the seven. */
    fun assetPath(id: String): String {
        val fixture = id.removeSuffix(".json")
        require(fixture in fixtureIds) { "$fixture is not one of the golden fixtures: ${fixtureIds.joinToString()}" }
        return "$ASSET_DIRECTORY/$fixture.json"
    }

    /** One fixture read from disk, for a developer's machine and for the tests. No `Context`, no assets. */
    fun readFile(path: String): String {
        check(isEnabled) { "golden fixtures are debug-only" }
        val file = File(path)
        require(file.isFile) { "no golden snapshot at $path" }
        return file.readText()
    }

    /** [readFile] decoded through the strict contract reader (legacy v3). */
    fun decodeFile(path: String): GoldenSnapshot =
        GoldenSnapshotContract.decode(readFile(path))

    /** Loads a `schemaVersion = 4` fixture from APK assets (`v4/<id>.json`) or a disk path. */
    fun loadV4(context: Context, idOrPath: String): GoldenSnapshotV4Dto {
        check(isEnabled) { "golden fixtures are debug-only" }
        return GoldenSnapshotContract.decodeV4(readV4(context, idOrPath))
    }

    /** Raw JSON for a `schemaVersion = 4` fixture from assets or disk. */
    fun readV4(context: Context, idOrPath: String): String {
        check(isEnabled) { "golden fixtures are debug-only" }
        if (isPath(idOrPath)) return readFile(idOrPath)
        return context.assets.open(assetPathV4(idOrPath)).use { it.readBytes().decodeToString() }
    }

    /** Asset path under `golden-snapshots/v4/` for any of the nine v4 fixture ids. */
    fun assetPathV4(id: String): String {
        val fixture = id.removeSuffix(".json")
        require(fixture in fixtureIdsV4) { "$fixture is not one of the v4 golden fixtures: ${fixtureIdsV4.joinToString()}" }
        return "$ASSET_DIRECTORY_V4/$fixture.json"
    }

    /** [readFile] decoded strictly as a `schemaVersion = 4` snapshot. */
    fun decodeFileV4(path: String): GoldenSnapshotV4Dto =
        GoldenSnapshotContract.decodeV4(readFile(path))
}
