package com.noop.widget

import com.noop.biohack.format.GooseMissing
import com.noop.core.CoreRead
import com.noop.corebridge.WidgetsAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.noop.domain.GooseSessionClocks
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import com.noop.allowsExternalLiveAccess
import android.os.SystemClock
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.updateAll
import com.noop.core.runCatchingCancellable
import com.noop.domain.GooseLogic
import com.noop.sample.inSample
import kotlin.math.roundToInt

/**
 * Whether the core has the night of [day] whole, or null when it does not say. Recovery and Rest are of a whole night, so both producers of
 * the widget and the morning report ask this before they give one.
 */
internal suspend fun settledNight(day: String): Boolean? = withContext(Dispatchers.IO) {
    val app = com.noop.NoopApplication.instanceOrNull()
    if (app != null && !app.isSampleProcess && widgetSourceUnavailable(app)) return@withContext null
    runCatchingCancellable { CoreRead.day(day)?.takeIf { it.day == day }?.sleepSettled }.getOrNull()
}

/** The stored 0 to 100 day Effort as the widget holds it: tenths of the 0 to 21 Strain on Today's tile. */
internal fun widgetStrainTenths(storedEffort: Double?): Int? =
    GooseLogic.effortToWhoopStrain(storedEffort?.takeIf { it.isFinite() })?.let { (it * 10).roundToInt() }

/** `12.6`, as Today's Strain tile prints it. */
internal fun widgetStrainText(tenths: Int): String = GooseLogic.formatStrain(tenths / 10.0)

internal fun widgetGeneration(context: Context): Long =
    com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 0L

internal fun widgetSourceUnavailable(context: Context): Boolean {
    val admission = com.noop.NoopApplication.writerAdmissionOrNull(context)
    return inSample() || GooseSessionClocks.current().capture().isSample || admission?.isSampleMode == true ||
        admission?.isQuarantined == true || admission?.currentScopedRestoreToken() != null ||
        admission?.isStartupBarrierOpen == false || com.noop.core.CoreStoreLatch.process.refusesWrites ||
        !allowsExternalLiveAccess(context)
}

/** One render and its tap use the same source, including in an already running Glance session. */
internal data class WidgetState(
    val generation: Long,
    val dark: Boolean,
    val snapshot: WidgetSnapshot = WidgetSnapshot(),
    val hour: Int = 0,
    val doses: DosesWidgetModel? = null,
    val pureOled: Boolean = false,
) {
    companion object {
        fun read(context: Context): WidgetState {
            val clock = GooseSessionClocks.current().capture()
            val generation = widgetGeneration(context)
            val snapshot = runCatchingCancellable {
                WidgetSnapshotStore.loadAt(context, clock.epochMs, clock.zone)
            }.getOrDefault(WidgetSnapshot())
            val live = !clock.isSample && !widgetSourceUnavailable(context) && generation == widgetGeneration(context)
            return WidgetState(generation, WidgetTheme.isDark(context), if (live) snapshot else WidgetSnapshot(),
                clock.instant.atZone(clock.zone).hour)
        }
    }
}

/**
 * The handful of numbers the home-screen widget shows, persisted to SharedPreferences so the
 * widget can render after a process restart (Glance recomposes from disk, not from app memory).
 */
data class WidgetSnapshot(
    /** Today's recovery / Charge 0–100, null until NOOP has scored enough nights (honest-blank). */
    val recoveryPct: Int? = null,
    /** Today's Rest 0–100 (the sleep_performance composite), null until last night is scored (#516). */
    val restPct: Int? = null,
    /** Today's Strain in tenths on the 0 to 21 scale Today prints, null until there's a HR window (#516). */
    val strainTenths: Int? = null,
    /** Heart rate to show: the live sample when streaming, else the last-known reading carried over so a
     *  momentary quiet patch (5/MG HR-profile lull, a reconnect) doesn't blank the widget. Null only when
     *  there is no recent reading at all. See [HrDisplay]. */
    val heartRate: Int? = null,
    /** True when [heartRate] is a carried-over reading rather than a fresh live sample — the widget dims it. */
    val heartRateStale: Boolean = false,
    /** Strap battery 0–100, null until the strap reports it. */
    val batteryPct: Int? = null,
    val connected: Boolean = false,
    /** The last [HrTrace.WINDOW_SEC] of heart rate, one point per minute, for the trace widget (#1957).
     *  Maintained by the STORE rather than by producers: `save` folds each live sample in and `load`
     *  hands back the pruned series, so nothing that pushes a snapshot had to learn about it. Empty
     *  until a live sample lands, which is also what a fresh install and a quiet strap look like. */
    val hrSeries: List<HrPoint> = emptyList(),
    /** Today's hourly stress curve for the stress widget (#2040), earliest to latest.
     *
     *  Unlike [hrSeries] this is NOT folded by the store. It arrives complete from whichever producer
     *  scored the day, so a push either carries a whole day or says nothing about stress at all, and
     *  `save` leaves the stored curve alone in the second case. That matters because the background
     *  service pushes heart rate without ever scoring stress, and a naive write would blank the curve
     *  every time the strap reported a beat. */
    val stressSeries: List<StressPoint> = emptyList(),
    /** Local epoch-day [stressSeries] was scored for, or null when this push carries no curve.
     *
     *  The nullability is the write signal, and the value is the staleness one: `load` drops a curve
     *  from any day but today, so the widget cannot show yesterday's afternoon under today's date while
     *  waiting for the first scorable hour after midnight. */
    val stressDay: Long? = null,
    /** Wall-clock millis of the last push, so the widget can show honest staleness. */
    val updatedAtMs: Long = 0L,
    /** Whether the night of [scoreDay] has arrived whole. Null when the core did not say; both producers then give no score of it. */
    val sleepSettled: Boolean? = null,
    /** The day of the three scores. */
    val scoreDay: String? = null,
) {
    /** Stands where "Rest" does while the night still arrives. */
    internal val restReason: String? get() = GooseMissing.Settling.text.takeIf { sleepSettled == false }
}

/**
 * Persists snapshots and tells Glance to recompose. Both producers funnel through [push]:
 * [com.noop.ble.WhoopConnectionService] (long-lived — the widget's heartbeat while the app UI is
 * closed) and [com.noop.ui.AppViewModel] (covers foreground use with the background service off).
 *
 * Throttled by [PushGate] (see its KDoc). CALLER CONTRACT (#82): collect with backpressure
 * (`conflate()` + `collect`), NEVER `collectLatest` — push suspends in Glance machinery longer than
 * the live-HR emission interval (~1/s), so collectLatest cancels every push mid-flight and the
 * widget starves on stale prefs forever while the strap streams.
 */
object WidgetSnapshotStore {
    private const val FILE = "noop_widget"
    private const val SOURCE = "widgetSourceGeneration"

    private fun sameSource(p: android.content.SharedPreferences, generation: Long) =
        WidgetsAdapter.acceptsSnapshot(p.getLong(SOURCE, -1L), generation)

    private fun editSnapshot(p: android.content.SharedPreferences, generation: Long) = p.edit().apply {
        // Never merge a retained HR or stress trace from a replaced store into a new push.
        if (!sameSource(p, generation)) clear()
        putLong(SOURCE, generation)
    }

    /** Prefs key for the encoded heart-rate trace (#1957). Its own key so an older build, or a wipe of
     *  the trace, leaves every scalar the other widgets read untouched. */
    private const val KEY_SERIES = "hrSeries"

    /** Prefs keys for the stress curve and the day it belongs to (#2040). Their own keys for the same
     *  reason the trace has one: an older build, or a day with nothing scored, must leave every scalar
     *  the other widgets read untouched. */
    private const val KEY_STRESS = "stressSeries"
    private const val KEY_STRESS_DAY = "stressDay"
    private const val KEY_STRESS_SCORED_AT = "stressScoredAt"
    private const val KEY_STRESS_FINGERPRINT = "stressFingerprint"

    private val SNAPSHOT_WIDGET_RECEIVERS = listOf(
        NoopWidgetReceiver::class.java,
        NoopCompactWidgetReceiver::class.java,
        HrWidgetReceiver::class.java,
        StressWidgetReceiver::class.java,
    )

    /** Test seam to deterministically control placement probing without a live launcher host. */
    @Volatile
    internal var placementProbeOverride: ((Context) -> Boolean?)? = null

    /**
     * T2-4: cached check for whether ANY snapshot-backed home-screen widget is placed.
     *
     * Invalidated immediately by all 4 widget receivers' `onEnabled`/`onDisabled`/`onUpdate` hooks
     * and refreshed automatically after [WidgetPlacementCache.FALLBACK_TTL_MS] in case a launcher
     * drops a broadcast. Fails OPEN (`true`, uncached) if [AppWidgetManager] is unavailable so a
     * transient host error never hides a placed widget.
     *
     * The sample has none. Every widget on the home screen is the user's own, and [push] stops here.
     */
    fun hasAnyPlacedWidget(context: Context): Boolean {
        if (widgetSourceUnavailable(context)) return false
        WidgetPlacementCache.hasAnyWidgetCached()?.let { return it }
        val app = context.applicationContext
        val override = placementProbeOverride
        val probed = if (override != null) override(app) else probeAnyPlacedWidgetViaAppWidgetManager(app)
        if (probed != null) {
            WidgetPlacementCache.record(probed)
            return probed
        }
        return true
    }

    /** Invalidate the cached placed-widget state (called by widget receivers on enable/disable/update). */
    fun invalidatePlacementCache() {
        WidgetPlacementCache.invalidate()
    }

    internal fun resetPlacementCacheForTest() {
        placementProbeOverride = null
        WidgetPlacementCache.resetForTest()
    }

    private fun probeAnyPlacedWidgetViaAppWidgetManager(app: Context): Boolean? = runCatching {
        val mgr = AppWidgetManager.getInstance(app) ?: return@runCatching null
        SNAPSHOT_WIDGET_RECEIVERS.any { receiver ->
            mgr.getAppWidgetIds(ComponentName(app, receiver)).isNotEmpty()
        }
    }.getOrNull()

    suspend fun push(
        context: Context,
        snap: WidgetSnapshot,
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
        expectedGeneration: Long? = null,
    ) {
        val app = context.applicationContext
        val generation = expectedGeneration ?: writerAdmission?.currentGeneration() ?: 0L
        if (widgetSourceUnavailable(app)) return
        // Fast non-suspending exits before acquiring the process writer lease.
        if (writerAdmission != null) {
            if (writerAdmission.isSampleMode) return
            if (expectedGeneration != null && !writerAdmission.isGenerationCurrent(expectedGeneration)) return
        }
        // T2-4: exit immediately BEFORE PushGate, SharedPrefs save(), and all 4 Glance Binder IPCs
        // when zero snapshot-backed widgets are placed.
        if (!hasAnyPlacedWidget(app) || widgetSourceUnavailable(app) || writerAdmission?.isGenerationCurrent(generation) == false) return
        // Cheap, non-suspending gate FIRST — at live-HR cadence (~1/s) almost every call ends here.
        val sameSource = sameSource(app.getSharedPreferences(FILE, Context.MODE_PRIVATE), generation)
        if (sameSource && !PushGate.admit(snap)) {
            WidgetTelemetry.notePushGated(snap.updatedAtMs)
            return
        }

        suspend fun runPush() {
            if (widgetSourceUnavailable(app) || writerAdmission?.isGenerationCurrent(generation) == false) return
            WidgetTelemetry.notePushAdmitted(snap.updatedAtMs)

            // Kept so a push that turns out to carry nothing new can put it back. All three widgets RENDER
            // this stamp — the HR card as a permanent "Updated <time>" line, the 2x2 and compact as their
            // disconnected "last seen" — so it is not the metadata the Apple twin can treat it as.
            val previousUpdatedAt = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                .getLong("updatedAt", 0L)

            // Persist before anything suspending, and only THEN mark the gate (#82: marking before the
            // write let a cancelled push burn the refresh window — the widget starved on stale prefs).
            save(app, snap, writerAdmission, generation)
            PushGate.markPushed(snap)

            val standardIds = runCatchingCancellable {
                GlanceAppWidgetManager(app).getGlanceIds(NoopGlanceWidget::class.java)
            }.getOrDefault(emptyList())
            val compactIds = runCatchingCancellable {
                GlanceAppWidgetManager(app).getGlanceIds(NoopCompactGlanceWidget::class.java)
            }.getOrDefault(emptyList())
            val hrIds = runCatchingCancellable {
                GlanceAppWidgetManager(app).getGlanceIds(HrGlanceWidget::class.java)
            }.getOrDefault(emptyList())
            val stressIds = runCatchingCancellable {
                GlanceAppWidgetManager(app).getGlanceIds(StressGlanceWidget::class.java)
            }.getOrDefault(emptyList())
            if (standardIds.isEmpty() && compactIds.isEmpty() && hrIds.isEmpty() && stressIds.isEmpty()) {
                // Admitted, but there is nowhere for it to go. Cache zero-widget state so subsequent
                // ticks skip save() + Glance IPCs until a widget is placed or the fallback TTL elapses.
                WidgetPlacementCache.record(false)
                WidgetTelemetry.notePushNoWidget()
                return
            }

            // Nothing the widgets DISPLAY changed, so there is nothing to send. Read back what they will
            // actually render rather than re-deriving it: `load` resolves staleness and prunes the trace,
            // and a guess at either would be the thing that drifts.
            if (widgetSourceUnavailable(app) || writerAdmission?.isGenerationCurrent(generation) == false) return
            val visible = runCatchingCancellable { load(app) }.getOrNull()
            if (visible != null && !RenderedGate.changed(visible, WidgetTheme.isDark(app)) && sameSource) {
                // The stamp reads "Updated <time>", so it names when the data is FROM. A push that carried
                // nothing new must not advance it: doing so would tell the reader 14:47 while showing them
                // 14:32's reading. Putting it back also keeps what the prefs hold and what the widget shows
                // in agreement, so a recomposition for some unrelated reason — a launcher restart, a resize
                // — cannot surface a time this push declined to display.
                if (previousUpdatedAt > 0L) {
                    runCatchingCancellable {
                        app.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                            .putLong("updatedAt", previousUpdatedAt).apply()
                    }
                }
                WidgetTelemetry.notePushUnchanged()
                return
            }

            // Update only the providers that actually have a widget placed. The ids are already in hand, and
            // `updateAll` on a provider with none still crosses into GlanceAppWidgetManager to discover that
            // for itself. Someone running just the HR widget was paying for two of those on every push.
            WidgetRevision.bump()
            if (standardIds.isNotEmpty()) runCatchingCancellable { NoopGlanceWidget().updateAll(app) }
            if (compactIds.isNotEmpty()) runCatchingCancellable { NoopCompactGlanceWidget().updateAll(app) }
            if (hrIds.isNotEmpty()) runCatchingCancellable { HrGlanceWidget().updateAll(app) }
            if (stressIds.isNotEmpty()) runCatchingCancellable { StressGlanceWidget().updateAll(app) }
        }

        if (writerAdmission == null) {
            runPush()
        } else {
            writerAdmission.admit(
                kind = com.noop.ProcessWriterAdmission.Kind.LIVE_MUTATION,
                expectedGeneration = generation,
            ) {
                runPush()
            }
        }
    }

    /**
     * Whether a stress widget is actually on a home screen.
     *
     * Exposed so a producer can skip SCORING for a widget nobody has placed. [push] already declines to
     * send in that case, but by then the work is done, and stress is the one field whose production
     * costs a day of heart-rate rows rather than a field read.
     */
    suspend fun hasStressWidget(context: Context): Boolean = stressWidgetPlacement(context) ?: false

    /**
     * Whether a stress widget is placed, or NULL when that could not be determined (#2120).
     *
     * [hasStressWidget] collapses the failure into `false`, which is right for a caller deciding whether
     * to do work: no answer means do nothing. It is wrong for a caller deciding when to try AGAIN, because
     * "no widget is placed" and "the widget host did not answer" want opposite things. The first is a
     * settled no; the second is a transient miss that left a placed widget blank, and the wearer sees it
     * until something else fills it.
     *
     * Crossing into GlanceAppWidgetManager is what can fail here, which is exactly the crossing the
     * caller's early stamp exists to keep off a hot collector, so the two decisions are entangled and
     * the uncertainty has to survive the call to be acted on.
     *
     * In the sample the answer is no, as in [hasAnyPlacedWidget].
     */
    suspend fun stressWidgetPlacement(context: Context): Boolean? {
        if (widgetSourceUnavailable(context)) return false
        return runCatchingCancellable {
            GlanceAppWidgetManager(context.applicationContext)
                .getGlanceIds(StressGlanceWidget::class.java).isNotEmpty()
        }.getOrNull()
    }

    /**
     * When stress was last scored for the widget, by EITHER path (#2185).
     *
     * The BLE service and the periodic worker both rescore on the same fifteen minutes, and neither can
     * see the other's clock: the service keeps its stamp in a field, which dies with the process and is
     * invisible to a worker anyway. Left alone, an install with background connection on would pay two
     * full passes every quarter hour, each reading a day of heart-rate rows, for one curve. Sharing the
     * stamp through the prefs both already write makes them cooperate rather than race.
     *
     * Zero means "never scored in this install", which is far enough in the past to admit any caller.
     */
    fun lastStressScoredAtMs(context: Context): Long =
        if (widgetSourceUnavailable(context)) 0L else context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .let { if (sameSource(it, widgetGeneration(context))) it.getLong(KEY_STRESS_SCORED_AT, 0L) else 0L }

    /**
     * The heart-rate fingerprint the last scoring pass saw, as text (#2185).
     *
     * [StressWidgetProducer] already refuses to re-read a day whose heart rate has not moved, but its
     * memo is a process field. A worker woken fifteen minutes after the app was killed starts with an
     * empty one and pays the full pass to rebuild a curve identical to the one on screen. That is the
     * COMMON case for the user this exists for: background connection off means no new rows arrive at
     * all between wakes, so every pass would be pure waste. Persisting the fingerprint gives the memo
     * something to survive on, at the cost of two indexed queries.
     *
     * Empty means "no idea", which admits the pass rather than skipping it.
     */
    fun lastStressFingerprint(context: Context): String =
        if (widgetSourceUnavailable(context)) "" else context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .let { if (sameSource(it, widgetGeneration(context))) it.getString(KEY_STRESS_FINGERPRINT, "").orEmpty() else "" }

    /** Record the fingerprint a scoring pass consumed, for [lastStressFingerprint]. */
    fun noteStressFingerprint(context: Context, fingerprint: String) {
        if (widgetSourceUnavailable(context)) return
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_STRESS_FINGERPRINT, fingerprint).apply()
    }

    /** Record a scoring attempt's stamp for [lastStressScoredAtMs]. */
    fun noteStressScored(context: Context, atMs: Long) {
        if (widgetSourceUnavailable(context)) return
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putLong(KEY_STRESS_SCORED_AT, atMs).apply()
    }

    /**
     * Write ONLY the stress fields, and refresh only the stress widget (#2185).
     *
     * [save] writes `recovery`, `rest`, `effort`, `battery` and `connected` unconditionally, because
     * every caller of it so far has been a push that knew all of them. A periodic rescore knows none:
     * it reads banked heart-rate rows and produces a curve, with no live link and therefore no battery,
     * no bpm and no connection state. Handing that through [push] would blank the other three widgets
     * every quarter of an hour, so the curve gets its own write instead of a fuller one being faked.
     *
     * `updatedAt` is deliberately untouched. That stamp is what the 2x2, compact and HR widgets render
     * as "Updated <time>" or "last seen", and it names when the READING is from; the stress widget does
     * not display it, so advancing it here would move a timestamp on three widgets whose data this call
     * did not refresh.
     */
    suspend fun pushStressOnly(
        context: Context,
        series: List<StressPoint>,
        epochDay: Long,
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
        expectedGeneration: Long? = null,
    ) {
        if (widgetSourceUnavailable(context)) return
        val app = context.applicationContext
        val generation = expectedGeneration ?: writerAdmission?.currentGeneration() ?: 0L
        suspend fun runStressPush() {
            if (widgetSourceUnavailable(app) || writerAdmission?.isGenerationCurrent(generation) == false) return
            editSnapshot(app.getSharedPreferences(FILE, Context.MODE_PRIVATE), generation)
                .putString(KEY_STRESS, StressTrace.encode(series))
                .putLong(KEY_STRESS_DAY, epochDay)
                .apply()
            val ids = runCatchingCancellable {
                GlanceAppWidgetManager(app).getGlanceIds(StressGlanceWidget::class.java)
            }.getOrDefault(emptyList())
            if (ids.isNotEmpty()) {
                WidgetRevision.bump()
                runCatchingCancellable { StressGlanceWidget().updateAll(app) }
            }
        }
        if (writerAdmission == null) {
            runStressPush()
        } else {
            writerAdmission.admit(
                kind = com.noop.ProcessWriterAdmission.Kind.LIVE_MUTATION,
                expectedGeneration = generation,
            ) {
                runStressPush()
            }
        }
    }

    fun save(
        context: Context,
        snap: WidgetSnapshot,
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
        generation: Long = widgetGeneration(context),
    ) {
        if (widgetSourceUnavailable(context) || writerAdmission?.isSampleMode == true ||
            writerAdmission?.isGenerationCurrent(generation) == false) return
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val e = editSnapshot(prefs, generation)
            .putString("scoreDay", snap.scoreDay)
            .putString("sleepSettled", snap.sleepSettled?.toString())
            .putInt("recovery", snap.recoveryPct ?: -1)
            .putInt("rest", snap.restPct ?: -1)
            .putInt("strainTenths", snap.strainTenths ?: -1)
            .putInt("battery", snap.batteryPct ?: -1)
            .putBoolean("connected", snap.connected)
            .putLong("updatedAt", snap.updatedAtMs)
        // Retain the last live HR across a quiet patch: only overwrite `hr`/`hrAt` when this push carries a
        // live sample; a null-HR push (strap quiet / mid-reconnect) leaves the last reading in place, and
        // `hrLive` records that the retained value is now a carry-over so the widget dims it (see HrDisplay).
        val live = (snap.heartRate ?: 0) > 0
        e.putBoolean("hrLive", live)
        if (live) {
            e.putInt("hr", snap.heartRate!!).putLong("hrAt", snap.updatedAtMs)
            // #1957: fold the sample into the trace. Read-modify-write is affordable here precisely
            // because PushGate already throttles an unchanged key to once a minute, which is the same
            // cadence HrTrace buckets at — so this runs about once per point, not once per sample.
            val nowSec = snap.updatedAtMs / 1000
            val folded = HrTrace.append(
                if (sameSource(prefs, generation)) HrTrace.decode(prefs.getString(KEY_SERIES, null)) else emptyList(),
                ts = nowSec, bpm = snap.heartRate!!, nowSec = nowSec,
            )
            e.putString(KEY_SERIES, HrTrace.encode(folded))
        }
        // Stress is written only by a push that scored it. A null day means "this push says nothing
        // about stress", which is every push from the BLE service, and overwriting on those would leave
        // the widget blank for all the minutes between one scoring pass and the next.
        if (snap.stressDay != null) {
            e.putString(KEY_STRESS, StressTrace.encode(snap.stressSeries))
                .putLong(KEY_STRESS_DAY, snap.stressDay)
        }
        if (!widgetSourceUnavailable(context) && writerAdmission?.isGenerationCurrent(generation) != false) e.apply()
    }

    fun load(context: Context): WidgetSnapshot {
        val read = GooseSessionClocks.current().capture()
        return loadAt(context, read.epochMs, read.zone)
    }

    internal fun loadAt(
        context: Context,
        nowMs: Long = GooseSessionClocks.current().capture().epochMs,
        zone: java.time.ZoneId = GooseSessionClocks.current().zone,
    ): WidgetSnapshot {
        if (widgetSourceUnavailable(context)) return WidgetSnapshot()
        val p = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (!sameSource(p, widgetGeneration(context))) return WidgetSnapshot()
        // Resolved ONCE via the canonical 04:00 logical day (`P1-6`) so stress curves do not drop
        // between 00:00 and 04:00 while StressWidgetProducer still scores D - 1.
        val today = com.noop.domain.LogicalDay.of(java.time.Instant.ofEpochMilli(nowMs), zone).toEpochDay()
        val (hr, hrStale) = HrDisplay.resolve(
            lastHr = p.getInt("hr", -1).takeIf { it > 0 },
            lastHrAtMs = p.getLong("hrAt", 0L),
            live = p.getBoolean("hrLive", false),
            nowMs = nowMs,
        )
        val scoreDay = p.getString("scoreDay", null)
        // The scores of the day before are not today's, also when nothing was pushed since 04:00. One of before this key is shown as it was.
        val isTheirDay = scoreDay == null || scoreDay == java.time.LocalDate.ofEpochDay(today).toString()
        return WidgetSnapshot(
            scoreDay = scoreDay,
            sleepSettled = p.getString("sleepSettled", null)?.toBooleanStrictOrNull().takeIf { isTheirDay },
            recoveryPct = p.getInt("recovery", -1).takeIf { it in 0..100 && isTheirDay },
            restPct = p.getInt("rest", -1).takeIf { it in 0..100 && isTheirDay },
            strainTenths = p.getInt("strainTenths", -1).takeIf { it in 0..210 && isTheirDay },
            heartRate = hr,
            heartRateStale = hrStale,
            batteryPct = p.getInt("battery", -1).takeIf { it in 0..100 },
            connected = p.getBoolean("connected", false),
            // Pruned on the way OUT as well as on the way in: a widget read hours after the last push
            // would otherwise draw a trace whose newest point is stale, under a header that already
            // dropped the number for being too old (see [HrDisplay.STALE_CAP_MS]).
            hrSeries = HrTrace.prune(
                HrTrace.decode(p.getString(KEY_SERIES, null)),
                nowSec = nowMs / 1000L,
            ),
            // Dropped on the way OUT when it belongs to a past logical day (04:00 rollover).
            stressSeries = p.getLong(KEY_STRESS_DAY, Long.MIN_VALUE)
                .takeIf { it == today }
                ?.let { StressTrace.decode(p.getString(KEY_STRESS, null)) }
                ?: emptyList(),
            // Surfaced only when it IS today, so this field can never disagree with the series above:
            // a loaded snapshot reporting yesterday's day beside an emptied curve would be a trap for
            // anything that later treated the pair as writable state.
            stressDay = p.getLong(KEY_STRESS_DAY, Long.MIN_VALUE).takeIf { it == today },
            updatedAtMs = p.getLong("updatedAt", 0L),
        )
    }
}

/**
 * Decides what live-HR the widget shows, extracted pure so it's unit-testable (WidgetHrDisplayTest).
 * The last reading is carried over so a brief quiet patch — the 5/MG HR-profile lull at rest, or a
 * reconnect that clears biometrics — doesn't blank the heart. It is DIMMED once it's a carry-over rather
 * than a fresh live sample, and DROPPED entirely once it's too old to stand for the wearer.
 */
internal object HrDisplay {
    /** A reading counts as a fresh live sample only if the last live push was within this window; past it
     *  (e.g. the app was killed mid-stream and never flipped `live` off) it's shown dimmed, not as live. */
    const val LIVE_MS = 2 * 60_000L

    /** Beyond this age the reading is dropped (widget shows "-") — too stale to represent HR at all. */
    const val STALE_CAP_MS = 15 * 60_000L

    /** @return (bpm to show or null, stale) — stale = shown but NOT a fresh live sample, so the widget dims it. */
    fun resolve(lastHr: Int?, lastHrAtMs: Long, live: Boolean, nowMs: Long): Pair<Int?, Boolean> {
        if (lastHr == null || lastHr <= 0) return null to false
        val age = nowMs - lastHrAtMs
        if (age < 0L || age > STALE_CAP_MS) return null to false          // too old regardless of the `live` flag
        val fresh = live && age <= LIVE_MS                    // a live push AND recent — not a stale carry-over
        return lastHr to !fresh
    }
}

/**
 * The second gate, after [PushGate]: does anything the widgets DISPLAY differ from what they were last
 * sent?
 *
 * [PushGate] deliberately does not know the heart-rate VALUE (only whether there is one), because
 * keying on it would admit a push per sample. That leaves a gap it cannot close: its 60-second timer
 * clause fires whether or not anything moved, so a strap that has gone quiet used to cost a full widget
 * update every minute — on the HR widget, a half-megabyte bitmap across a Binder transaction to draw
 * exactly what was already on screen.
 *
 * The Apple side has had this since #1957 (`WidgetPublish.saveAndReloadIfChanged` +
 * `WidgetSnapshot.renderedContentChanged`); Android did not, and was doing strictly more work per push
 * for identical data.
 *
 * Deliberately NOT the Apple rule, which also declines a reload when only the TRACE advanced. WidgetKit
 * rebuilds a timeline on its own schedule, so a point persisted without a reload still reaches the
 * screen; Glance has no such rebuild (`updatePeriodMillis="0"`), so declining there would freeze the
 * chart at rest until the number itself moved. This skips only when NOTHING changed, which is free.
 * Whether the trace-only case is worth its cost is a question for the widget cost counters.
 *
 * The key spans every field any of the three widgets renders, so "nothing changed" means none of them
 * had anything to show — a narrower per-widget gate would be a different, visible trade.
 *
 * The APPEARANCE is in the key even though it is not in the snapshot. The widgets read
 * `theme.appearance` themselves at composition, and nothing refreshes them when it changes — today a
 * theme flip reaches the screen only because every push updated unconditionally. Leaving it out would
 * have meant a widget sat in the wrong colours until something unrelated moved, which is a regression
 * this gate would have introduced rather than a cost it inherited. Resolved through [WidgetTheme] so it
 * cannot disagree with what the widgets themselves decide.
 *
 * `updatedAtMs` is the one field held OUT, and it is the reason this gate needed thought rather than a
 * port. All three widgets display it, so including it would mean the key changed on every push and the
 * gate could never fire; excluding it naively would freeze a visible clock. The resolution is that the
 * stamp names when the DATA is from, not when the app last woke: [WidgetSnapshotStore.push] restores
 * the previous value when it declines, so a frozen stamp is the truthful one. The Apple twin sidesteps
 * this entirely because no widget family there renders the timestamp.
 */
internal object RenderedGate {
    private var last: String? = null

    /** True when [visible] differs from what was last sent. The first call after a process start always
     *  admits: the widgets may be showing something an earlier process left them. */
    @Synchronized
    fun changed(visible: WidgetSnapshot, dark: Boolean): Boolean {
        val newest = visible.hrSeries.lastOrNull()
        // The stress curve joins the key (#2040). Without it a pass that scored a fresh hour, and
        // changed nothing else, would be declined here as "nothing the widgets display changed" and the
        // curve would sit an hour behind whatever unrelated value moved next.
        val newestStress = visible.stressSeries.lastOrNull { it.level != null }
        val key = "${visible.scoreDay}|${visible.sleepSettled}|${visible.recoveryPct}|${visible.restPct}|${visible.strainTenths}|" +
            "${visible.batteryPct}|${visible.connected}|${visible.heartRate}|" +
            "${visible.heartRateStale}|${visible.hrSeries.size}|${newest?.ts}|${newest?.bpm}|" +
            "${visible.stressSeries.size}|${newestStress?.ts}|${newestStress?.level}|" +
            "$dark"
        val differs = key != last
        last = key
        return differs
    }

    @Synchronized
    fun resetForTest() { last = null }
}

/**
 * The push-throttle decision, extracted pure so it's unit-testable (PushGateTests). Meaningful
 * changes (recovery, battery 5%-bucket, connection, and HR presence — so the FIRST heart-rate
 * sample shows immediately, #82) admit straight away; an unchanged key re-admits once per
 * [HR_REFRESH_MS] so the displayed HR still ticks. Glance re-inflation is far heavier than a
 * notification post, hence the gate.
 */
internal object PushGate {
    private const val HR_REFRESH_MS = 60_000L

    private var lastKey: String? = null
    private var lastPushAtMs = 0L

    private fun keyOf(snap: WidgetSnapshot): String =
        // Rest + Effort join the change-key (#516) so a freshly-scored 2x2 score lands immediately, the
        // same way recovery does — not waiting out the HR refresh window.
        // Stress is deliberately NOT in this key. Two producers push snapshots and only one of them
        // scores stress, so keying on the curve would make the count alternate between N and 0 as the
        // BLE service and the view model took turns, flipping the key on every push and admitting all
        // of them — the exact throttle this gate exists to apply. [RenderedGate] covers the curve
        // instead, and covers it better: it reads back what was STORED, so it sees the same thing
        // whichever producer last wrote. A curve that arrives while this gate is closed waits at most
        // HR_REFRESH_MS, against an hourly score.
        "${snap.scoreDay}|${snap.sleepSettled}|${snap.recoveryPct}|${snap.restPct}|${snap.strainTenths}|" +
            "${snap.batteryPct?.div(5)}|${snap.connected}|${snap.heartRate != null}"

    fun admit(snap: WidgetSnapshot): Boolean =
        keyOf(snap) != lastKey || snap.updatedAtMs - lastPushAtMs >= HR_REFRESH_MS

    fun markPushed(snap: WidgetSnapshot) {
        lastKey = keyOf(snap)
        lastPushAtMs = snap.updatedAtMs
    }

    fun resetForTest() {
        lastKey = null
        lastPushAtMs = 0L
    }
}

/**
 * Process-scoped cache of whether any snapshot-backed Glance widget is currently placed on a home
 * screen (T2-4). Invalidated by every widget receiver's `onEnabled`/`onDisabled`/`onUpdate` hooks,
 * with a periodic [FALLBACK_TTL_MS] expiry so missed launcher broadcasts self-heal.
 */
internal object WidgetPlacementCache {
    const val FALLBACK_TTL_MS = 30L * 60_000L

    private class Entry(val hasAny: Boolean, val recordedAtMs: Long)

    @Volatile private var entry: Entry? = null
    @Volatile internal var clockMs: () -> Long = { SystemClock.elapsedRealtime() }

    fun hasAnyWidgetCached(nowMs: Long = clockMs()): Boolean? {
        val current = entry ?: return null
        if (nowMs - current.recordedAtMs >= FALLBACK_TTL_MS) return null
        return current.hasAny
    }

    fun record(hasAny: Boolean, nowMs: Long = clockMs()) {
        entry = Entry(hasAny, nowMs)
    }

    fun invalidate() {
        entry = null
    }

    fun resetForTest() {
        entry = null
        clockMs = { SystemClock.elapsedRealtime() }
    }
}
