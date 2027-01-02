package com.noop.core

import android.content.Context
import android.util.Log
import com.noop.NoopApplication
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownStore
import com.noop.biohack.BiohackFileGate
import com.noop.prefs.UnitPrefs
import com.noop.prefs.HrvWindow
import com.noop.data.WhoopRepository
import com.noop.ble.PuffinExperiment
import com.noop.data.PairedDeviceRow
import com.noop.domain.AppLanguagePrefs
import com.noop.domain.GooseSessionClocks
import com.noop.domain.GooseSessionClock
import com.noop.domain.ReadContext
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitSystem
import com.noop.sample.SampleContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

enum class SampleVariant(val wire: String) {
    base("base"),
    area5("area5");

    companion object {
        fun fromWire(raw: String?): SampleVariant = when (raw?.trim()) {
            null, "", "base" -> base
            "area5" -> area5
            else -> throw IllegalArgumentException("Unknown sample variant: $raw")
        }
    }
}

/**
 * Application-owned host orchestration for the shared Swift core (`RC-H4 Wave 2`).
 *
 * Keeps Android app preferences, APK asset unpacking, localization selection, device registry
 * queries, and startup lifecycle in `:app` while delegating raw JNI and writer/scope locking
 * to `:ble-native`'s [CoreRuntime].
 */
object CoreShadowHost {
    private const val TAG = "CoreShadowHost"
    /** The core's packaged resources, read from the APK assets by [installResources]. */
    internal val RESOURCES = listOf(
        "whoop_protocol.json",
        "food-bls.tsv",
        "food-bls.json",
        "food-usda.tsv",
        "food-usda.json",
    )

    /** The sample person (`spec/sample-person.json`), the only sample data there is. An asset of every build. */
    private const val SAMPLE_PERSON = "sample-person.json"
    private const val SAMPLE_CLOCK_MARKER = "core/.sample-clock-ms"

    /**
     * Immutable store-open clock configuration (`DC-DUR-716`).
     * A sample clock instant may be bound only when [isSampleSession] is true; live store opens reject any sample clock.
     */
    data class OpenConfig(
        val isSampleSession: Boolean = false,
        val sampleClockNowMs: Long? = null,
    ) {
        init {
            require(sampleClockNowMs == null || isSampleSession) {
                "Sample clock instant cannot be bound to a live session open"
            }
        }

        companion object {
            val LIVE = OpenConfig(isSampleSession = false, sampleClockNowMs = null)
        }
    }

    // Only the isolated sample process may publish its session, including to its IO workers.
    @Volatile
    internal var sampleClock: GooseSessionClock? = null
        private set

    private fun openReading(context: Context, config: OpenConfig): ReadContext {
        if (!config.isSampleSession) return GooseSessionClocks.current().capture()
        check((context.applicationContext as? NoopApplication)?.isSampleProcess == true)
        val ms = config.sampleClockNowMs ?: return GooseSessionClocks.live().capture().copy(isSample = true)
        sampleClock?.capture()?.takeIf { it.epochMs == ms }?.let { return it }
        val home = context.assets.open(SAMPLE_PERSON).bufferedReader().use {
            ZoneId.of(JSONObject(it.readText()).getJSONObject("person").getString("timeZone"))
        }
        return ReadContext(Instant.ofEpochMilli(ms), home, isSample = true)
    }

    private fun sampleClockMarkerFile(context: Context): File =
        File(context.filesDir, SAMPLE_CLOCK_MARKER)

    internal fun resolveOpenConfig(context: Context, explicit: OpenConfig? = null): OpenConfig {
        val isSampleProcess = (context.applicationContext as? NoopApplication)?.isSampleProcess == true
        if (!isSampleProcess) {
            require(explicit == null || (!explicit.isSampleSession && explicit.sampleClockNowMs == null)) {
                "Sample clock configuration is disallowed on a live store open"
            }
            return OpenConfig.LIVE
        }
        if (explicit != null) {
            return explicit
        }
        val marker = sampleClockMarkerFile(context)
        val persistedMs = if (SampleContext.mayOpen(marker) && marker.isFile) {
            runCatching { marker.readText(Charsets.UTF_8).trim().toLong() }.getOrNull()
        } else {
            null
        }
        return OpenConfig(isSampleSession = true, sampleClockNowMs = persistedMs)
    }

    private fun persistSampleClockMarker(app: NoopApplication, sampleClockNowMs: Long?) {
        val marker = sampleClockMarkerFile(app)
        if (!SampleContext.mayOpen(marker)) return
        if (sampleClockNowMs == null) {
            runCatching { marker.delete() }
            return
        }
        marker.parentFile?.mkdirs()
        val tmp = File(marker.parentFile, "${marker.name}.tmp")
        tmp.writeText(sampleClockNowMs.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(marker)) {
            marker.writeText(sampleClockNowMs.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    val available: Boolean
        get() = CoreRuntime.available

    val running: Boolean
        get() = CoreRuntime.running

    fun startMainActor(context: Context) = CoreRuntime.start(context)

    /** True once the store is open and the core has the list of the user's straps. False: ask again at the next read. */
    fun ensureStarted(context: Context, deviceId: String, followActive: Boolean = true): Boolean {
        if (!openStore(context, deviceId)) return false
        CoreWearerBody.send(ProfileStore.from(context))
        val listed = followDevices(context, deviceId.takeIf { followActive })
        val prefs = NoopPrefs.of(context)
        com.noop.ui.recovery.GooseRestMode(prefs).sync(null, adoptLegacy = true)
        return listed
    }

    /**
     * Opens the core's store; true once it is open. While it is not running every open is paced by
     * [CoreStoreAvailability.open], whoever asks (a read, a strap connect, a scoring pass, an import): after a failed open
     * only one open per cooldown runs (the start-up identity's warm retries re-open on their own schedule), a caller let in
     * before a failure that ended while it waited on the core's start-up lock opens nothing, and a refused caller gets
     * false at once, as a failed open answers. With the store running this is the call it always was.
     */
    fun openStore(context: Context, deviceId: String = "", openConfig: OpenConfig? = null): Boolean {
        val config = resolveOpenConfig(context, openConfig)
        return openStore(context, deviceId, config, openReading(context, config))
    }

    private fun openStore(context: Context, deviceId: String, config: OpenConfig, reading: ReadContext): Boolean {
        val store = File(context.filesDir, "core/noop-core.sqlite")
        // The sample's process opens the sample's store and no other, whatever context it was asked through.
        if (!SampleContext.mayOpen(store)) {
            Log.e(TAG, "not the sample's own store; nothing opened")
            return false
        }
        if (config.isSampleSession) {
            check((context.applicationContext as? NoopApplication)?.isSampleProcess == true)
            sampleClock = config.sampleClockNowMs?.let { GooseSessionClocks.fixed(reading.instant, reading.zone, isSample = true) }
        }
        store.parentFile?.mkdirs()
        val app = context.applicationContext as? NoopApplication
        val resolvedDeviceId = if (deviceId.isEmpty() && app?.isSampleProcess == true) {
            WhoopRepository.WHOOP_SOURCE
        } else {
            deviceId
        }
        // Running: the call it always was. A core that did not load (the library or its main actor failed) is a store that
        // cannot open, and is counted as one: that person gets the unavailable screen, not an empty shell. Such an open
        // returns at once, before any copy, so pacing it costs nothing. JVM unit tests have no core either, and are not
        // counted: their application (`JvmUnitTestNoopApplication`) calls `CoreStoreAvailability.quietForTest` before its
        // start-up, so each of their opens runs as the plain call, neither paced nor counted.
        if (CoreRuntime.running) {
            return CoreRuntime.openStore(store.path, resolvedDeviceId) {
                installResources(context, config, reading)
            }
        }
        // A restore stopped half way. The file may be the old store, the backup's, or missing, and opening it would update it or
        // make an empty one. It is not counted as a store that failed: the restore's own card says what is wrong (`RestoreHold`).
        if (DoseArchive.isRecoveryQuarantined(context)) return false
        return CoreStoreAvailability.process.open { mayStart ->
            // `mayStart` runs inside the core's start-up lock, just before the whole-store open: one compare-and-set, no wait.
            CoreRuntime.openStore(store.path, resolvedDeviceId) {
                mayStart() && installResources(context, config, reading)
            }
        }
    }

    /**
     * Fills the two empty stores of the sample's process from the sample person, and returns the day it filled them for.
     * The core writes them (`core.seedSample`), through the functions that store what a user does. This blocks until the
     * core is done. It throws when a store did not open or the core did not finish, so a half-filled sample is never shown.
     *
     * With [fixedClock], for a gate, the app's clock and time zone stand at the file's own moment, and every date is the
     * file's. Without it the core moves the dates so that the file's day is today, and leaves out what is still to come.
     */
    internal fun fillSample(
        app: NoopApplication,
        fixedClock: Boolean,
        variant: SampleVariant = SampleVariant.base,
    ): LocalDate {
        check(app.isSampleProcess) { "Only the sample's own process is filled with the sample." }
        val started = android.os.SystemClock.elapsedRealtime()
        val json = app.assets.open(SAMPLE_PERSON).use { it.readBytes().decodeToString() }
        val file = JSONObject(json)
        val person = file.getJSONObject("person")
        val reading = if (fixedClock) {
            val home = ZoneId.of(person.getString("timeZone"))
            val pinned = LocalDateTime.parse(file.getString("asOf")).atZone(home).toInstant()
            GooseSessionClocks.fixed(pinned, home, isSample = true).capture()
        } else {
            GooseSessionClocks.live().capture().copy(isSample = true)
        }
        val openConfig = OpenConfig(isSampleSession = true, sampleClockNowMs = reading.epochMs.takeIf { fixedClock })
        persistSampleClockMarker(app, openConfig.sampleClockNowMs)
        val now = reading.instant
        val zone = reading.zone

        check(openStore(app, WhoopRepository.WHOOP_SOURCE, openConfig, reading)) { "The core's store did not open." }
        followDevices(app, WhoopRepository.WHOOP_SOURCE)
        val journal = File(CoreBiohack.defaultDbPath(app))
        check(SampleContext.mayOpen(journal)) { "The dose journal is not the sample's own." }
        check(!journal.exists()) { "An earlier sample is still there." }
        val args = JSONObject()
            .put("json", json)
            .put("dbPath", journal.path)
            .put("clock", if (fixedClock) "file" else "phone")
            .put("nowEpochSec", now.epochSecond)
            .put("zone", CoreGooseWire.encode(CoreGooseWire.ZoneRecord.of(zone, now)))
            .put("variant", variant.wire)
        val answer = BiohackFileGate.journal.swiftSide { CoreRuntime.call("core.seedSample", args.toString()) }
        val settings = JSONObject(checkNotNull(answer) { "The core gave no answer." })
        if (settings.has("error")) {
            runCatching { journal.delete() }
            error("The sample was not filled: ${settings.optString("error")}")
        }

        writeSampleSettings(app, person, settings)
        // The store opened before the body was written, so it is sent again: the core's zones, maximum and energy rest on it.
        check(CoreWearerBody.send(ProfileStore.from(app))) { "The core did not take the sample's body." }
        scoreSample(app)
        CoreReaderState.noteDataChanged()
        Log.i(TAG, "sample filled in ${android.os.SystemClock.elapsedRealtime() - started} ms")
        return reading.logicalDay
    }

    /**
     * The seed writes what an import holds. What Goose works out from the strap comes from the pass every phone runs, with
     * the same settings, and from the rebuild the sample's first body leaves owed. No score is written here.
     */
    private fun scoreSample(app: NoopApplication) {
        val strap = WhoopRepository.WHOOP_SOURCE
        followDevices(app, strap)
        val profile = ProfileStore.from(app)
        val experiment = PuffinExperiment.from(app)
        var reached: Double? = null
        while (true) {
            val scored = CoreAnalysis.analyzeAndWait(
                strap, profile,
                effortBanister = NoopPrefs.banisterEffort(app),
                sleepStagerV2 = experiment.experimentalSleepV2,
                motionAwareWake = experiment.motionAwareWake,
                deepHrvWindow = UnitPrefs.hrvWindow(app) == HrvWindow.DEEP_SLEEP,
                dayCycleMode = NoopPrefs.dayCycleMode(app).persistedValue,
                healthspan = CoreFeatures.healthspan(app),
                rhythmAge = CoreFeatures.rhythmAge(app),
                extras = CoreAnalysis.extras(
                    app, profile, backstop = true, spo2CandidateDisplay = NoopPrefs.spo2CandidateDisplay(app),
                ),
            )
            check(scored) { "The core did not score the sample." }
            // A rebuild goes on one slice with each pass. A slice that got no further is not asked for again.
            val owed = CoreHistoryRebuild.read()?.fraction ?: return
            if (reached?.let { owed <= it } == true) return
            reached = owed
        }
    }

    /**
     * The sample person's settings, written to the sample's own: what the core returned, and the body from the file, which
     * the core does not return. No alarm is turned on. Android has no setting for bedtime. It takes the usual middle of the
     * night less half the sleep need (`NoopPrefs.caffeineBedtimeMinutes`), so the middle that gives this bedtime is written.
     */
    private fun writeSampleSettings(app: NoopApplication, person: JSONObject, settings: JSONObject) {
        val sleepNeed = settings.getInt("sleepNeedMinutes")
        WindDownStore.from(app).sleepNeedMinutes = sleepNeed
        SmartAlarmStore.from(app).targetMinutes = settings.getInt("wakeMinute")
        NoopPrefs.setHabitualMidsleepMinutes(app, (settings.getInt("bedtimeMinute") + sleepNeed / 2) % (24 * 60))
        UnitSystem.entries.firstOrNull { it.raw == settings.getString("units") }?.let { NoopPrefs.setUnitSystem(app, it) }

        val body = ProfileStore.from(app)
        body.sex = person.getString("sex")
        body.dateOfBirth = LocalDate.parse(person.getString("birthDate"))
        body.heightCm = person.getDouble("heightCm")
        body.weightKg = person.getDouble("weightKg")
        if (!settings.isNull("highestHeartRate")) body.hrMaxOverride = settings.getInt("highestHeartRate")
    }

    /** Tells the core which straps are the user's. False when the list could not be read: the core keeps the one it had,
     *  which at a start is none, and then the nights of every other strap are missing. */
    fun followDevices(context: Context, activeId: String?): Boolean {
        if (!CoreRuntime.running) return false
        val app = context.applicationContext as? NoopApplication
        if (app?.isSampleProcess == true) {
            val sampleId = activeId?.takeIf { it.isNotEmpty() } ?: WhoopRepository.WHOOP_SOURCE
            CoreRuntime.followDevices(sampleId) { listOf(WhoopRepository.WHOOP_SOURCE) }
            return true
        }
        var read = app == null
        CoreRuntime.followDevices(activeId) {
            app?.let { a ->
                runCatching {
                    runBlocking(Dispatchers.IO) { a.deviceRegistry.all() }
                }.onFailure { Log.w(TAG, "registry unreadable; the core keeps its registered straps: ${it.message}") }
                    .onSuccess { read = true }
                    .getOrNull()
            }?.let(::registeredWhoopIds)
        }
        return read
    }

    internal fun registeredWhoopIds(rows: List<PairedDeviceRow>): List<String> =
        rows.filter { it.brand.equals("WHOOP", ignoreCase = true) }.map { it.id }

    fun syncTimeZone(zoneId: ZoneId = GooseSessionClocks.current().zone): Boolean {
        val reading = GooseSessionClocks.current().capture(zoneId)
        return CoreRuntime.syncTimeZone(reading.zone, reading.instant)
    }

    internal fun buildTimeZonePayload(zoneId: ZoneId, now: Instant): JSONObject =
        CoreRuntime.buildTimeZonePayload(zoneId, now)

    internal fun resolveFoodLanguageCode(
        selectedTag: String?,
        defaultLocale: Locale = Locale.getDefault(),
    ): String {
        val raw = (selectedTag ?: defaultLocale.language).trim()
        val code = raw.substringBefore('-').substringBefore('_').lowercase(Locale.US)
        return if (code == "de") "de" else "en"
    }

    fun applyLanguage(context: Context) {
        if (!CoreRuntime.available) return
        val dir = File(context.filesDir, "core-resources").apply { mkdirs() }
        val selectedTag = AppLanguagePrefs.selected(context).storageValue
        val foodLang = resolveFoodLanguageCode(selectedTag)
        val args = JSONObject().put("language", foodLang)
        localizationFile(context, dir)?.path?.let { args.put("l10n", it) }
        CoreRuntime.call("core.setLanguage", args.toString())
        CoreReaderState.noteDataChanged()
    }

    fun flushAndAwaitQueuedEvents(): Boolean = CoreRuntime.flushAndAwaitQueuedEvents()

    @Suppress("UNUSED_PARAMETER")
    fun confirmsHistoryAck(context: Context): Boolean = true

    fun awaitBanked(endData: ByteArray, timeoutMs: Long): Boolean =
        CoreRuntime.awaitBanked(endData, timeoutMs)

    fun mayAck(confirms: Boolean, coreRunning: Boolean, banked: () -> Boolean): Boolean =
        CoreRuntime.mayAck(confirms, coreRunning, banked)

    private fun installResources(context: Context, openConfig: OpenConfig, reading: ReadContext): Boolean {
        val isSampleProcess = (context.applicationContext as? NoopApplication)?.isSampleProcess == true
        require(isSampleProcess || (!openConfig.isSampleSession && openConfig.sampleClockNowMs == null)) {
            "Sample clock configuration is disallowed on a live store open"
        }
        val dir = File(context.filesDir, "core-resources").apply { mkdirs() }
        val stamp = apkStamp(context)
        val marker = File(dir, ".installed")
        val current = stamp != null && RESOURCES.all { File(dir, it).isFile } &&
            runCatching { marker.readText() }.getOrNull() == stamp
        if (!current) {
            for (name in RESOURCES) {
                val target = File(dir, name)
                val installed = runCatching {
                    context.assets.open(name).use { input -> target.outputStream().use { input.copyTo(it) } }
                }.onFailure { Log.e(TAG, "resource $name not unpacked; core session not started: ${it.message}") }
                if (installed.isFailure) return false
            }
            stamp?.let { runCatching { marker.writeText(it) } }
        }
        val tzArgs = buildTimeZonePayload(reading.zone, reading.instant)
        val foodLang = resolveFoodLanguageCode(AppLanguagePrefs.selected(context).storageValue)
        val args = JSONObject().put("dir", dir.path)
            .put("home", File(context.filesDir, "core-home").apply { mkdirs() }.path)
            .put("tzId", tzArgs.getString("tzId"))
            .put("tzOffsetSec", tzArgs.getInt("tzOffsetSec"))
            .put("transitions", tzArgs.getJSONArray("transitions"))
            .put("language", foodLang)
        if (isSampleProcess && openConfig.isSampleSession && openConfig.sampleClockNowMs != null) {
            args.put("sampleClockNowMs", openConfig.sampleClockNowMs)
        }
        localizationFile(context, dir)?.let { args.put("l10n", it.path) }
        val result = CoreRuntime.call("core.setResources", args.toString())
        val ready = runCatching { JSONObject(result.orEmpty()).optBoolean("ok") }.getOrDefault(false)
        if (!ready) Log.e(TAG, "protocol schema not installed; core session not started: $result")
        return ready
    }

    private fun localizationFile(context: Context, dir: File): File? {
        val tag = AppLanguagePrefs.selected(context).storageValue ?: Locale.getDefault().language
        val code = tag.substringBefore('-').lowercase()
        if (code == "en") return null
        val target = File(dir, "l10n.json")
        val key = apkStamp(context)?.let { "$it:$code" }
        val marker = File(dir, ".l10n-installed")
        if (key != null && target.isFile && runCatching { marker.readText() }.getOrNull() == key) return target
        return runCatching {
            context.assets.open("core-l10n/$code.l10n").use { input -> target.outputStream().use { input.copyTo(it) } }
            key?.let { runCatching { marker.writeText(it) } }
            target
        }.getOrNull()
    }

    private fun apkStamp(context: Context): String? = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
    }.getOrNull()
}
