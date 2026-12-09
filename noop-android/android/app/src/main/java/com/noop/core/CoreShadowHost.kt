package com.noop.core

import android.content.Context
import android.util.Log
import com.noop.NoopApplication
import com.noop.data.PairedDeviceRow
import com.noop.ui.AppLanguagePrefs
import com.noop.prefs.NoopPrefs
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * Application-owned host orchestration for the shared Swift core (`RC-H4 Wave 2`).
 *
 * Keeps Android app preferences, APK asset unpacking, localization selection, device registry
 * queries, and startup lifecycle in `:app` while delegating raw JNI and writer/scope locking
 * to `:ble-native`'s [CoreRuntime].
 */
object CoreShadowHost {
    private const val TAG = "CoreShadowHost"
    private val RESOURCES = listOf(
        "whoop_protocol.json",
        "exercise-catalog.json",
        "food-bls.tsv",
        "food-bls.json",
        "food-usda.tsv",
        "food-usda.json",
    )

    val available: Boolean
        get() = CoreRuntime.available

    val running: Boolean
        get() = CoreRuntime.running

    fun startMainActor(context: Context) = CoreRuntime.start(context)

    fun ensureStarted(context: Context, deviceId: String, followActive: Boolean = true) {
        if (!openStore(context, deviceId)) return
        followDevices(context, deviceId.takeIf { followActive })
        val prefs = NoopPrefs.of(context)
        com.noop.ui.recovery.GooseRestMode(prefs).sync(null, adoptLegacy = true)
    }

    fun openStore(context: Context, deviceId: String = ""): Boolean {
        val store = File(context.filesDir, "core/noop-core.sqlite").apply { parentFile?.mkdirs() }
        return CoreRuntime.openStore(store.path, deviceId) { installResources(context) }
    }

    fun followDevices(context: Context, activeId: String?) {
        if (!CoreRuntime.running) return
        CoreRuntime.followDevices(activeId) {
            val app = context.applicationContext as? NoopApplication
            app?.let { a ->
                runCatching {
                    runBlocking(Dispatchers.IO) { a.deviceRegistry.all() }
                }.onFailure { Log.w(TAG, "registry unreadable; the core keeps its registered straps: ${it.message}") }
                    .getOrNull()
            }?.let(::registeredWhoopIds)
        }
    }

    internal fun registeredWhoopIds(rows: List<PairedDeviceRow>): List<String> =
        rows.filter { it.brand.equals("WHOOP", ignoreCase = true) }.map { it.id }

    fun syncTimeZone(zoneId: ZoneId = ZoneId.systemDefault()): Boolean =
        CoreRuntime.syncTimeZone(zoneId, Instant.now())

    internal fun buildTimeZonePayload(zoneId: ZoneId, now: Instant = Instant.now()): JSONObject =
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

    private fun installResources(context: Context): Boolean {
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
        val tzArgs = CoreRuntime.buildTimeZonePayload(ZoneId.systemDefault(), Instant.now())
        val foodLang = resolveFoodLanguageCode(AppLanguagePrefs.selected(context).storageValue)
        val args = JSONObject().put("dir", dir.path)
            .put("home", File(context.filesDir, "core-home").apply { mkdirs() }.path)
            .put("tzId", tzArgs.getString("tzId"))
            .put("tzOffsetSec", tzArgs.getInt("tzOffsetSec"))
            .put("transitions", tzArgs.getJSONArray("transitions"))
            .put("language", foodLang)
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
