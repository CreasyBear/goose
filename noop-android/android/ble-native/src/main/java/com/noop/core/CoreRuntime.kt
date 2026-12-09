package com.noop.core

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * Authoritative immutable native-reader scope identity for shared core read caching (W6.2 P1 #1).
 */
data class CoreReaderScope(
    val storeGeneration: Long,
    val activeDeviceId: String,
    val registeredSourcesHash: String,
) {
    fun cacheToken(): String = "$storeGeneration:$activeDeviceId:$registeredSourcesHash"
}

data class CoreReaderSnapshot(
    val scope: CoreReaderScope,
    val generation: Long,
    val revision: Long,
)

/**
 * Public non-strap native core runtime surface exported by `:ble-native` (`RC-H4 Wave 2`).
 *
 * Consumed by `:app` core domain adapters and host orchestrators (`CoreShadowHost`,
 * `CoreReaderState`, `CoreAnalysis`, `CoreRead`, `CoreDb`, `CoreBackup`, etc.). UI code must
 * never import or call `CoreRuntime` directly (enforced by `BLE_UI_INTERNAL`).
 */
object CoreRuntime {
    val available: Boolean
        get() = SwiftCore.available

    val running: Boolean
        get() = CoreShadow.running

    val dataRevision: StateFlow<Long>
        get() = CoreShadow.dataRevision

    val readerScope: CoreReaderScope
        get() = CoreShadow.readerScope

    var passLogSink: ((String) -> Unit)?
        get() = CoreShadow.passLogSink
        set(value) { CoreShadow.passLogSink = value }

    fun start(context: Context) = SwiftCore.start(context)

    fun call(op: String, args: String): String? = SwiftCore.call(op, args)

    fun readDay(day: String): String? = SwiftCore.readDay(day)
    fun readNights(from: Long, to: Long): String? = SwiftCore.readNights(from, to)
    fun readNaps(from: Long, to: Long): String? = SwiftCore.readNaps(from, to)
    fun readSeries(metric: String, from: String, to: String): String? = SwiftCore.readSeries(metric, from, to)
    fun readHeartRate(from: Long, to: Long): String? = SwiftCore.readHeartRate(from, to)

    fun exportBackup(dest: String, scratch: String, version: String, build: String, settings: String?): String? =
        SwiftCore.exportBackup(dest, scratch, version, build, settings)

    fun importBackup(source: String, scratch: String, allowOversize: Boolean): String? =
        SwiftCore.importBackup(source, scratch, allowOversize)

    fun seedDemo(): Int = SwiftCore.seedDemo()

    fun readerScopeToken(): String = CoreShadow.readerScopeToken()
    fun readerScopeSnapshot(): CoreReaderSnapshot = CoreShadow.readerScopeSnapshot()
    fun <T> withReaderScope(block: (CoreReaderSnapshot) -> T): T = CoreShadow.withReaderScope(block)
    fun noteDataChanged() = CoreShadow.noteDataChanged()
    fun noteDoseJournalChanged() = CoreShadow.noteDoseJournalChanged()
    val storeRevision: StateFlow<Long>
        get() = CoreShadow.storeRevision

    fun openStore(storePath: String, deviceId: String, installResources: () -> Boolean): Boolean =
        CoreShadow.openStore(storePath, deviceId, installResources)

    fun openStoreOnce(
        deviceId: String,
        start: (String) -> Boolean,
        setFamily: (Boolean) -> Unit = SwiftCore::shadowFamily,
        resetTally: () -> Unit = SwiftCore::shadowResetTally,
    ): Boolean = CoreShadow.openStoreOnce(deviceId, start, setFamily, resetTally)

    fun followDevices(activeId: String?, readRegistry: () -> List<String>?) =
        CoreShadow.followDevices(activeId, readRegistry)

    fun applyDevicesUpdate(
        activeId: String?,
        registered: List<String>?,
        publishSource: (() -> Unit)? = null,
        invoker: ((String) -> String?)? = null,
    ): Boolean = CoreShadow.applyDevicesUpdate(activeId, registered, publishSource, invoker)

    fun buildTimeZonePayload(zoneId: ZoneId, now: Instant): JSONObject =
        CoreShadow.buildTimeZonePayload(zoneId, now)

    fun syncTimeZone(zoneId: ZoneId, now: Instant): Boolean =
        CoreShadow.syncTimeZone(zoneId, now)

    fun applyLanguagePath(l10nPath: String?) = CoreShadow.applyLanguagePath(l10nPath)

    fun flushAndAwaitQueuedEvents(): Boolean = CoreShadow.flushAndAwaitQueuedEvents()

    fun analyzeAndWait(
        owner: String,
        age: Int,
        sex: String,
        weightKg: Double,
        heightCm: Double,
        hrMaxOverride: Int,
        effortBanister: Boolean,
        sleepStagerV2: Boolean,
        motionAwareWake: Boolean,
        deepHrvWindow: Boolean,
        dayCycleMode: String,
        healthspan: Boolean,
        rhythmAge: Boolean,
        extras: String,
    ): Boolean = CoreShadow.analyzeAndWait(
        owner, age, sex, weightKg, heightCm, hrMaxOverride,
        effortBanister, sleepStagerV2, motionAwareWake, deepHrvWindow,
        dayCycleMode, healthspan, rhythmAge, extras,
    )

    fun committedAnalysis(owner: String, waitForPass: (String) -> Boolean): Boolean =
        CoreShadow.committedAnalysis(owner, waitForPass)

    fun flushPassLog(sink: ((String) -> Unit)? = CoreShadow.passLogSink): Int =
        CoreShadow.flushPassLog(sink = sink)

    fun rescoreAfterEdit(day: String, days: Int = 21): Boolean =
        CoreShadow.rescoreAfterEdit(day, days)

    fun restModeCall(op: String, args: JSONObject): String? =
        CoreShadow.restModeCall(op, args)

    fun analysisWitness(): String? = CoreShadow.analysisWitness()
    fun today(): String? = CoreShadow.today()
    fun tally(): String? = CoreShadow.tally()
    fun awaitBanked(endData: ByteArray, timeoutMs: Long): Boolean = CoreShadow.awaitBanked(endData, timeoutMs)
    fun mayAck(confirms: Boolean, coreRunning: Boolean, banked: () -> Boolean): Boolean =
        CoreShadow.mayAck(confirms, coreRunning, banked)

    fun hashRegisteredSources(ids: List<String>): String = CoreShadow.hashRegisteredSources(ids)
    fun devicesArgs(activeId: String, registered: List<String>?): String = CoreShadow.devicesArgs(activeId, registered)

    fun resetScopeForTest(
        started: Boolean = false,
        storeGen: Long = 0L,
        activeId: String = "",
        registered: List<String> = emptyList(),
        invoker: (String) -> String? = { args -> SwiftCore.call("shadow.devices", args) },
    ) = CoreShadow.resetScopeForTest(started, storeGen, activeId, registered, invoker)
}
