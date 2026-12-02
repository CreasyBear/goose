package com.noop.ui.goose

import android.content.Context
import android.content.Intent
import com.noop.analytics.AcquisitionMode
import com.noop.analytics.BatteryModeSlope
import com.noop.ble.LiveState
import com.noop.ble.companion.CompanionStatus
import com.noop.ble.ledger.ClockOffsetReason
import com.noop.ble.ledger.FirmwareCapabilityRecord
import com.noop.ble.ledger.LinkIdentity
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.PacketClass
import com.noop.ble.ledger.PacketInventory
import com.noop.ble.ledger.PacketSeen
import com.noop.ble.ledger.PacketSensorMap
import com.noop.ble.ledger.TriState
import com.noop.core.CoreRead
import com.noop.data.BatteryProvenance
import com.noop.data.BatterySample
import com.noop.data.DailyMetric
import com.noop.data.DemoSeeder
import com.noop.data.ImportSummary
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.stability.HealthCheckId
import com.noop.stability.HealthCheckItem
import com.noop.stability.HealthStatus
import com.noop.stability.SystemHealthReport
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Goose Traditional WHOOP shell preference & pure UI domain logic.
 * Default ON so the private goose APK opens into the calm 4-tab + center `+`
 * WHOOP layout; switchable back to Classic Forge via Settings or `--ez goose_ui false`.
 */
object GooseUi {
    private const val PREFS = "goose_ui"
    private const val KEY_ENABLED = "enabled"
    const val EXTRA = "goose_ui"
    const val DEFAULT = true

    fun enabled(context: Context, intent: Intent?): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (intent?.hasExtra(EXTRA) == true) {
            prefs.edit().putBoolean(KEY_ENABLED, intent.getBooleanExtra(EXTRA, DEFAULT)).apply()
        }
        return prefs.getBoolean(KEY_ENABLED, DEFAULT)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).commit()
    }
}

enum class GooseTab(val label: String) {
    Today("Today"),
    Sleep("Sleep"),
    Trends("Trends"),
    More("More"),
}

enum class TrendsSegment(val label: String) {
    Trends("Trends"),
    HealthMonitor("Health Monitor"),
}

enum class TrendsRange(val label: String, val heading: String, val days: Long) {
    Week("1W", "This week", 7L),
    Month("1M", "Last 30 days", 30L),
    SixMonths("6M", "Last 6 months", 182L),
    All("ALL", "All history", 3650L),
}

enum class RecoveryTier { High, Medium, Low, Calibrating }

enum class GooseHealthDotTone { Ok, Warn, Critical, Neutral }

/** Tri-state daily journal answer preserving scientific distinction: Skip != No. */
enum class JournalTriState { Yes, No, Skip }

/** Honest day-level provenance distinguishing imported WHOOP CSV rows from live MG strap scoring. */
enum class GooseDayProvenance(val storageKey: String, val badgeLabel: String) {
    WhoopCsvImport("whoop_csv_import", "WHOOP CSV Import"),
    MgLive("goose_mg_live", "MG Live"),
}

/** UI state for Goose Settings → Import WHOOP History. */
data class WhoopBridgeImportState(
    val importing: Boolean = false,
    val lastSummary: ImportSummary? = null,
    val storedWhoopDays: Int = 0,
    val importedWhoopCsvDays: Int = 0,
    val storedWhoopWorkouts: Int = 0,
    val earliestDay: String? = null,
    val latestDay: String? = null,
)

data class StrainTargetBand(val min: Double, val max: Double, val guidance: String)

data class HrZoneSlice(
    val zone: Int,
    val name: String,
    val rangeLabel: String,
    val minutes: Double,
    val fraction: Float,
)

/**
 * Local-day cardiac trace coordinates (`0f..1f` over `dayStartSec..dayEndSec` in [ZoneId])
 * plotting real or demo `CoreRead.HeartPoint` timestamps verbatim without shifting provenance.
 */
data class GooseDayTraceMapping(
    val dayStartSec: Long,
    val dayEndSec: Long,
    val normalizedPoints: List<Pair<Float, Double>>,
    val sleepWindow: Pair<Float, Float>?,
    val activityWindows: List<Pair<Float, Float>>,
)

/**
 * Arithmetically reconciled sleep breakdown ensuring displayed time-in-bed, asleep duration, and
 * awake duration always agree with the bedtime-to-wake header (`night.endTs - night.startTs`).
 */
data class GooseSleepBreakdown(
    val asleepMin: Double?,
    val inBedMin: Double?,
    val deepMin: Double,
    val remMin: Double,
    val lightMin: Double,
    val awakeMin: Double,
    val efficiencyPct: Double?,
)

/** One Strap Hub identity cell: the reading, and the short line under it. */
data class StrapIdentityCell(val value: String, val sub: String = "")

/** How a PACKETS row or its trailing readout is toned. The panel maps these to `GooseColors`. */
enum class PacketTone { VALUE, ZERO, UNKNOWN }

/** One PACKETS row: labels, numbers and a time only. [child] marks a stream under its parent type. */
data class StrapPacketRow(
    val type: String,
    val name: String,
    val count: String,
    val last: String,
    val tone: PacketTone,
    val child: Boolean = false,
)

/** What the Strap Hub PACKETS panel shows (#100). */
data class StrapPacketReadout(val trailing: String, val trailingTone: PacketTone, val rows: List<StrapPacketRow>)

/** What the Strap Hub IDENTITY panel shows. Every state is stated; none is a bare dash. */
data class StrapIdentityReadout(
    val model: StrapIdentityCell,
    val hardware: StrapIdentityCell,
    val firmware: StrapIdentityCell,
    val serial: StrapIdentityCell,
    val pairing: StrapIdentityCell,
    /** At most two factual lines: what this firmware has shown, and the last firmware change. */
    val notes: List<String>,
    /** Set when the readout is the last persisted link rather than a live one. */
    val lastSeen: String?,
)

/** What the Strap Hub TIME BASE panel shows (#95, #96). */
data class StrapTimeBaseReadout(
    val offset: StrapIdentityCell,
    val rtt: StrapIdentityCell,
    val rr: StrapIdentityCell,
)

/** Three-cell Strap Hub drain telemetry row: SOURCE | LIVE %/HR | PASSIVE %/HR (#98, #99). */
data class StrapDrainReadout(
    val source: StrapIdentityCell,
    val live: StrapIdentityCell,
    val passive: StrapIdentityCell,
)

enum class CompanionTone { QUIET, DIM, PENDING, HELD, LIVE, WARN }

/** What the Strap Hub PROTOCOL & SAFETY GATES Companion Presence row shows (wo-cdm, #106). */
data class StrapCompanionReadout(
    val label: String,
    val tone: CompanionTone,
    val checked: Boolean,
    val switchEnabled: Boolean,
)

/**
 * Pure formatting, tiering, and telemetry math helpers (zero Android framework dependency
 * so every rule is unit-tested under JVM).
 */
object GooseLogic {

    private val FMT_MMM_D: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)
    private val FMT_EEEE_MMM_D: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE, MMM d", Locale.US)
    private val FMT_EEE_MMM_D: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)
    private val FMT_HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    private val FMT_HH_MM_SS: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    private val FMT_D_MMM: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.US)
    private val FMT_D_MMM_HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.US)
    private val datePillFmtCache = ConcurrentHashMap<Locale, DateTimeFormatter>()
    private val epochTimeFmtCache = ConcurrentHashMap<Locale, DateTimeFormatter>()

    fun recoveryTier(charge: Double?): RecoveryTier = when {
        charge == null -> RecoveryTier.Calibrating
        charge >= 67.0 -> RecoveryTier.High
        charge >= 34.0 -> RecoveryTier.Medium
        else -> RecoveryTier.Low
    }

    /** WHOOP-style optimal strain band derived from today's Recovery (CHARGE). */
    fun strainTargetBand(charge: Double?): StrainTargetBand = when (recoveryTier(charge)) {
        RecoveryTier.High -> StrainTargetBand(14.0, 18.0, "Primed for high cardiovascular load")
        RecoveryTier.Medium -> StrainTargetBand(10.0, 14.0, "Maintain fitness with moderate strain")
        RecoveryTier.Low -> StrainTargetBand(0.0, 9.9, "Prioritize restorative movement & sleep")
        RecoveryTier.Calibrating -> StrainTargetBand(8.0, 12.0, "Calibrating personal baseline")
    }

    fun formatDurationMinutes(minutes: Double?): String {
        if (minutes == null || minutes < 0.0) return "—"
        val total = minutes.roundToInt()
        val h = total / 60
        val m = total % 60
        return if (h > 0) "${h}h ${m.toString().padStart(2, '0')}m" else "${m}m"
    }

    fun formatHrvMs(hrv: Double?): String =
        hrv?.let { "${it.roundToInt()} ms" } ?: "— ms"

    fun formatBpm(bpm: Int?): String =
        bpm?.let { "$it bpm" } ?: "— bpm"

    /** Exact inverse of NOOP's 0–100 Effort storage (`UnitFormat.EFFORT_SCALE_FACTOR = 21.0 / 100.0`). */
    const val EFFORT_TO_WHOOP_FACTOR: Double = 21.0 / 100.0

    fun effortToWhoopStrain(storedEffort: Double?): Double? =
        storedEffort?.let { (it * EFFORT_TO_WHOOP_FACTOR).coerceIn(0.0, 21.0) }

    fun formatStrain(strain0To21: Double?): String =
        strain0To21?.let { String.format(Locale.US, "%.1f", it.coerceIn(0.0, 21.0)) } ?: "—"

    fun formatStrainFromEffort(storedEffort: Double?): String =
        formatStrain(effortToWhoopStrain(storedEffort))

    fun formatPercent(value: Double?): String =
        value?.let { "${it.roundToInt().coerceIn(0, 100)}%" } ?: "—"

    fun formatRespRate(rpm: Double?): String =
        rpm?.let { String.format(Locale.US, "%.1f rpm", it) } ?: "— rpm"

    fun formatSignedDelta(value: Double?, baseline: Double?, decimals: Int = 0, unit: String = ""): String? {
        if (value == null || baseline == null) return null
        val diff = value - baseline
        val threshold = if (decimals == 0) 0.5 else 0.05
        val suffix = when {
            unit.isEmpty() -> ""
            unit == "%" -> "%"
            else -> " $unit"
        }
        if (abs(diff) < threshold) return "±0$suffix"
        val num = if (decimals == 0) diff.roundToInt().toString() else String.format(Locale.US, "%.${decimals}f", diff)
        val sign = if (diff > 0) "+" else ""
        return "$sign$num$suffix"
    }

    /** Pluralized session counter for Layer B headers (`1 SESSION` vs `2 SESSIONS`). */
    fun formatSessionCount(count: Int): String = if (count == 1) "1 SESSION" else "$count SESSIONS"

    /** Section title on Today screen: `TODAY`, `YESTERDAY`, or uppercase short date (`NOV 22`). */
    fun formatDaySectionTitle(date: LocalDate, today: LocalDate): String = when (date) {
        today -> "TODAY"
        today.minusDays(1) -> "YESTERDAY"
        else -> date.format(FMT_MMM_D).uppercase(Locale.US)
    }

    /** Formats storage sizes in MB or GB (`>= 1024 MB` -> `X.X GB`). */
    fun formatStorageMb(mb: Double): String {
        val safe = mb.coerceAtLeast(0.0)
        return when {
            safe >= 1024.0 -> String.format(Locale.US, "%.1f GB", safe / 1024.0)
            safe >= 10.0 -> String.format(Locale.US, "%.0f MB", safe)
            else -> String.format(Locale.US, "%.1f MB", safe)
        }
    }

    /** Concise System Health panel summary avoiding DB/disk duplication. */
    fun formatSystemHealthSummary(report: SystemHealthReport): String {
        val total = report.checks.size
        val crit = report.checks.count { it.status == HealthStatus.CRITICAL }
        val warn = report.checks.count { it.status == HealthStatus.WARN }
        return when {
            crit > 0 -> "$total CHECKS · $crit CRITICAL"
            warn > 0 -> "$total CHECKS · $warn WARN"
            else -> "$total CHECKS · ALL OK"
        }
    }

    /** Formats the Database & Storage check row using MB/GB units cleanly. */
    fun formatDbStorageSummary(item: HealthCheckItem, dbMb: Double, freeMb: Double): String {
        if (item.id != HealthCheckId.DB_INTEGRITY_STORAGE) return item.summary
        val dbLabel = formatStorageMb(dbMb)
        val freeLabel = formatStorageMb(freeMb)
        return when (item.status) {
            HealthStatus.OK -> "$dbLabel DB · $freeLabel free"
            HealthStatus.WARN -> "Low storage ($freeLabel free)"
            HealthStatus.CRITICAL -> if (item.summary.contains("Integrity", ignoreCase = true)) {
                item.summary
            } else {
                "Critical storage ($freeLabel free)"
            }
        }
    }

    /** Visual dot severity for System Health rows: unpaired strap / BT off stays neutral, never green OK. */
    fun systemHealthDotTone(item: HealthCheckItem): GooseHealthDotTone {
        if (item.id == HealthCheckId.SYNC_FRESHNESS &&
            item.status == HealthStatus.OK &&
            (item.summary.contains("No strap paired", ignoreCase = true) ||
                item.summary.contains("Bluetooth off", ignoreCase = true))
        ) {
            return GooseHealthDotTone.Neutral
        }
        return when (item.status) {
            HealthStatus.OK -> GooseHealthDotTone.Ok
            HealthStatus.WARN -> GooseHealthDotTone.Warn
            HealthStatus.CRITICAL -> GooseHealthDotTone.Critical
        }
    }

    /** Strips redundant trailing `Δ` from vital row titles (e.g. `Skin Temp Δ` -> `Skin Temp`). */
    fun formatVitalTitle(label: String): String =
        label.removeSuffix(" Δ").trim()

    /** Strips stray whitespace before `%` (e.g. `97 %` -> `97%`) and redundant `Δ` before `°`. */
    fun formatVitalValue(formattedValue: String?): String =
        formattedValue?.replace(" %", "%")?.replace("Δ°", "°") ?: "—"

    /**
     * Normalizes `--` ranges in personal baseline captions: uses `" to "` whenever the upper bound
     * carries an explicit sign (`-0.6 to +0.8 °C`) so `-` and `+` never collide, uses en-dash `–`
     * elsewhere (`within 45–122 ms`), and strips redundant `vs baseline · ` / `Δ` noise.
     */
    fun normalizeVitalRangeCaption(caption: String?): String? =
        caption
            ?.replace("vs baseline · ", "")
            ?.replace("Δ°", "°")
            ?.replace(" %", "%")
            ?.replace(Regex("""\s--\s(?=[+-])"""), " to ")
            ?.replace(" -- ", "–")

    /**
     * Converts donor `Vital.deltaText` (e.g. `(-31)`, `(+0)`, `(+0.5)`, `(-0.8)`) into explicit
     * unit-suffixed deltas (`-31 ms`, `±0 bpm`, `+0.5 rpm`, `+1%`, `-0.8 °C`).
     */
    fun formatVitalDelta(rawDelta: String?, unit: String): String? {
        val inner = rawDelta?.trim()?.removePrefix("(")?.removeSuffix(")")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val cleanUnit = unit.replace("Δ", "")
        val suffix = when {
            cleanUnit.isEmpty() -> ""
            cleanUnit == "%" -> "%"
            else -> " $cleanUnit"
        }
        val parsed = inner.toDoubleOrNull()
        if (parsed != null && abs(parsed) < 1e-9) {
            return "±0$suffix"
        }
        return "$inner$suffix"
    }

    fun formatDatePill(date: LocalDate, today: LocalDate): String = when (date) {
        today -> "TODAY"
        today.minusDays(1) -> "YESTERDAY"
        else -> {
            val locale = Locale.getDefault()
            val fmt = datePillFmtCache.computeIfAbsent(locale) { DateTimeFormatter.ofPattern("EEE d MMM", it) }
            date.format(fmt).uppercase(locale)
        }
    }

    /** Calm Layer C editorial date line, e.g. `Tuesday, Nov 24` (or `Yesterday · Nov 23`). */
    fun formatEditorialDate(date: LocalDate, today: LocalDate): String = when (date) {
        today -> date.format(FMT_EEEE_MMM_D)
        today.minusDays(1) -> "Yesterday · ${date.format(FMT_MMM_D)}"
        else -> date.format(FMT_EEE_MMM_D)
    }

    /** Short single-letter weekday tick (`M`, `T`, `W`, ...) from an ISO `YYYY-MM-DD` day string. */
    fun shortWeekdayTick(dayIso: String): String = runCatching {
        LocalDate.parse(dayIso).dayOfWeek.name.first().toString()
    }.getOrDefault(dayIso.takeLast(2))

    /** Number of lit chronograph segments for a [0..1] fraction across [segments] ticks. */
    fun microTickActiveCount(fraction: Float?, segments: Int): Int {
        if (fraction == null || segments <= 0) return 0
        if (fraction <= 0f) return 0
        return (fraction.coerceIn(0f, 1f) * segments).roundToInt().coerceIn(1, segments)
    }

    /** Compact Layer C 1-line human readiness line. */
    fun calmReadinessNote(day: CoreRead.Day?): String {
        if (day?.charge == null) return "Wear your strap overnight to calibrate baseline."
        val target = strainTargetBand(day.charge)
        val band = "${formatStrain(target.min)}–${formatStrain(target.max)}"
        return when (recoveryTier(day.charge)) {
            RecoveryTier.High -> "Primed for load · Optimal strain $band"
            RecoveryTier.Medium -> "Steady baseline · Optimal strain $band"
            RecoveryTier.Low -> "Prioritize recovery · Keep strain below ${formatStrain(target.max)}"
            RecoveryTier.Calibrating -> "Calibrating baseline · Optimal strain $band"
        }
    }

    /** Quiet inline provenance caption (no loud border pill). */
    fun formatQuietProvenance(provenance: GooseDayProvenance?): String = when (provenance) {
        GooseDayProvenance.WhoopCsvImport -> "WHOOP CSV baseline · Local"
        GooseDayProvenance.MgLive -> "MG Live · Local"
        null -> "Local store"
    }

    fun formatRelativeSync(lastSyncSec: Long?, nowSec: Long = System.currentTimeMillis() / 1000L): String {
        if (lastSyncSec == null || lastSyncSec <= 0L) return "No sync this session"
        val delta = (nowSec - lastSyncSec).coerceAtLeast(0L)
        return when {
            delta < 60L -> "Synced just now"
            delta < 3600L -> "Synced ${delta / 60L}m ago"
            delta < 86400L -> "Synced ${delta / 3600L}h ago"
            else -> "Synced ${delta / 86400L}d ago"
        }
    }

    fun dayInsight(day: CoreRead.Day?, baselines: Map<CoreRead.Metric, Double>): String {
        if (day == null || (day.charge == null && day.rest == null && day.effort == null)) {
            return "Wear your strap overnight to build personal Recovery, Sleep, and Strain baselines."
        }
        val tier = recoveryTier(day.charge)
        val hrvDelta = formatSignedDelta(day.hrv, baselines[CoreRead.Metric.Hrv], 0, "ms")
        val rhrDelta = formatSignedDelta(day.restingHr?.toDouble(), baselines[CoreRead.Metric.RestingHr], 0, "bpm")
        val lead = when (tier) {
            RecoveryTier.High -> "Green Recovery (${formatPercent(day.charge)}): body is primed for strain."
            RecoveryTier.Medium -> "Yellow Recovery (${formatPercent(day.charge)}): steady baseline for moderate load."
            RecoveryTier.Low -> "Red Recovery (${formatPercent(day.charge)}): elevated physiological stress — prioritize recovery."
            RecoveryTier.Calibrating -> "Recovery calibrating from recent sleep & HRV history."
        }
        val signals = buildList {
            if (hrvDelta != null) add("HRV $hrvDelta vs 7d")
            if (rhrDelta != null) add("RHR $rhrDelta vs 7d")
        }
        return if (signals.isEmpty()) lead else "$lead ${signals.joinToString(" · ")}."
    }

    /**
     * Computes 5 WHOOP/Karvonen HR zones from 5-minute CoreRead.HeartPoint buckets.
     * Each point represents ~5 minutes when spacing is standard; we clamp deltas to [1, 10] min.
     */
    fun computeHrZones(points: List<CoreRead.HeartPoint>, maxHr: Int): List<HrZoneSlice> {
        val safeMax = maxHr.coerceIn(130, 220).toDouble()
        val labels = listOf(
            Triple(1, "Very Light", "50–60%"),
            Triple(2, "Light", "60–70%"),
            Triple(3, "Moderate", "70–80%"),
            Triple(4, "Hard", "80–90%"),
            Triple(5, "Max", "90–100%"),
        )
        val mins = DoubleArray(5)
        if (points.isNotEmpty()) {
            val sorted = points.sortedBy { it.ts }
            for (i in sorted.indices) {
                val p = sorted[i]
                val pct = (p.bpm / safeMax) * 100.0
                if (pct < 50.0) continue
                val stepMin = if (i + 1 < sorted.size) {
                    ((sorted[i + 1].ts - p.ts) / 60.0).coerceIn(1.0, 10.0)
                } else 5.0
                val idx = when {
                    pct >= 90.0 -> 4
                    pct >= 80.0 -> 3
                    pct >= 70.0 -> 2
                    pct >= 60.0 -> 1
                    else -> 0
                }
                mins[idx] += stepMin
            }
        }
        val total = mins.sum().coerceAtLeast(1.0)
        return labels.mapIndexed { idx, (z, name, range) ->
            HrZoneSlice(
                zone = z,
                name = name,
                rangeLabel = range,
                minutes = mins[idx],
                fraction = if (mins.sum() <= 0.0) 0f else (mins[idx] / total).toFloat().coerceIn(0f, 1f),
            )
        }
    }

    fun formatEpochTime(tsSec: Long): String {
        val locale = Locale.getDefault()
        val fmt = epochTimeFmtCache.computeIfAbsent(locale) { DateTimeFormatter.ofPattern("h:mm a", it) }
        return Instant.ofEpochSecond(tsSec)
            .atZone(ZoneId.systemDefault())
            .format(fmt)
    }

    /** Spike-suppressed held peak HR, omitted when null (never `0 bpm`). */
    fun formatPeakHeld(peakHeld: Int?): String? = peakHeld?.let { "$it bpm" }

    /**
     * Strict post-workout HRR-60s drop (exact signed bpm).
     * Null omits the row — NEVER renders `"0 bpm"` for a missing reading; a measured 0 renders `"0 bpm"`.
     */
    fun formatHrr60(hrr60: Double?): String? {
        if (hrr60 == null || !hrr60.isFinite()) return null
        if (hrr60 == 0.0) return "0 bpm"
        val magnitude = abs(hrr60)
        val value = if (magnitude % 1.0 == 0.0) magnitude.toInt().toString() else magnitude.toString()
        return "${if (hrr60 > 0) "+" else "−"}$value bpm"
    }

    /** Analytics-only active workout window (`HH:mm – HH:mm`), emitted only when trimmed. */
    fun formatTrimWindow(
        trim: com.noop.analytics.WorkoutTrim.Result?,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String? {
        if (trim == null || !trim.trimmed) return null
        val startStr = Instant.ofEpochSecond(trim.start).atZone(zone).format(FMT_HH_MM)
        val endStr = Instant.ofEpochSecond(trim.end).atZone(zone).format(FMT_HH_MM)
        return "$startStr – $endStr"
    }

    /** Coverage percentage (`"43%"`), emitted only when [lowCoverage] is true and [coverage] is known. */
    fun formatCoveragePercent(coverage: Double?, lowCoverage: Boolean): String? {
        if (!lowCoverage || coverage == null || !coverage.isFinite()) return null
        val pct = (coverage.coerceIn(0.0, 1.0) * 100.0).roundToInt()
        return "$pct%"
    }

    /** A source label is shared by tracked and retroactive workouts; require the acknowledged Stop. */
    fun matchesTrackedStop(row: com.noop.data.WorkoutRow, stop: com.noop.data.WorkoutRow?): Boolean =
        stop != null && row.source == stop.source && row.deviceId == stop.deviceId &&
            row.sport == stop.sport && row.startTs == stop.startTs && row.endTs == stop.endTs

    const val IDENTITY_UNRESOLVED = "Unresolved"
    const val IDENTITY_NOT_READ = "Not read on this link"
    const val IDENTITY_DECLINED = "Strap declined the read"

    /**
     * The Strap Hub IDENTITY panel, from the link row ([row]: the live link's, or the last persisted one),
     * the capability row for its firmware, and the live state. The model is what the strap attested over
     * DIS, or `Unresolved`: it is never assumed to be an MG. [firmwareChange] is the newest row that
     * recorded a firmware change, so the line outlives the link it happened on.
     */
    fun strapIdentityReadout(
        row: LinkLedgerRecord?,
        capability: FirmwareCapabilityRecord?,
        live: LiveState,
        firmwareChange: LinkLedgerRecord? = row?.takeIf { it.firmwareChangedFrom != null },
        zone: ZoneId = ZoneId.systemDefault(),
    ): StrapIdentityReadout {
        val declined = row?.disState == LinkIdentity.DIS_REFUSED
        val unread = if (declined) IDENTITY_DECLINED else IDENTITY_NOT_READ
        fun day(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).format(FMT_D_MMM)

        val model = when {
            row == null -> StrapIdentityCell(IDENTITY_UNRESOLVED, "No link recorded")
            row.variant != LinkIdentity.VARIANT_UNRESOLVED -> StrapIdentityCell("WHOOP ${row.variant}", "Attested by strap")
            row.hardwareFamily == "whoop4" -> StrapIdentityCell("WHOOP 4.0", "By GATT service")
            else -> StrapIdentityCell(IDENTITY_UNRESOLVED, row.disModel?.let { "Model $it" } ?: "Not attested")
        }
        val firmwareVersion = row?.firmwareVersion ?: live.strapFirmware?.takeIf { live.connected }
        val firmware = when {
            firmwareVersion == null -> StrapIdentityCell(unread)
            row?.fwSource == LinkIdentity.FW_SOURCE_HELLO -> StrapIdentityCell(firmwareVersion, "Hello")
            row?.fwSource == LinkIdentity.FW_SOURCE_DIS -> StrapIdentityCell(firmwareVersion, "DIS")
            else -> StrapIdentityCell(firmwareVersion)
        }
        val pairing = when {
            row?.bondState == "BOND_BONDED_ENCRYPTED" -> StrapIdentityCell("Paired", "Encrypted bond")
            row?.bondRefusal == LinkIdentity.BOND_REFUSAL_SMP_AUTH ->
                StrapIdentityCell("Not paired", "Live HR only — strap declined pairing")
            row?.bondRefusal == LinkIdentity.BOND_REFUSAL_HELLO_UNANSWERED ->
                StrapIdentityCell("Not paired", "Live HR only — hello unanswered")
            row == null -> StrapIdentityCell("Not paired", "No link recorded")
            else -> StrapIdentityCell("Not paired", "No encrypted bond on this link")
        }
        val capabilityNote = when {
            capability == null -> null
            capability.historyServed == TriState.NO && capability.liveHrServed == TriState.YES ->
                "History not served while live HR flows"
            capability.helloDecoded == TriState.NO ->
                "Hello not decoded (${capability.helloShapeBytes ?: "?"}-byte body) — firmware read from DIS"
            else -> null
        }
        val changeNote = firmwareChange?.let { c ->
            val from = c.firmwareChangedFrom
            val to = c.firmwareVersion
            if (from == null || to == null) null else "Firmware changed $from → $to · ${day(c.startedAtMs)}"
        }
        return StrapIdentityReadout(
            model = model,
            hardware = StrapIdentityCell(row?.disHwRev ?: unread),
            firmware = firmware,
            serial = StrapIdentityCell(row?.disSerialPrefix?.let { "$it…" } ?: unread, if (row?.disSerialPrefix != null) "Prefix only" else ""),
            pairing = pairing,
            notes = listOfNotNull(capabilityNote, changeNote),
            lastSeen = row?.takeIf { !live.connected }?.let {
                val at = Instant.ofEpochMilli(it.endedAtMs ?: it.startedAtMs).atZone(zone)
                "Last seen ${at.format(FMT_D_MMM_HH_MM)}"
            },
        )
    }

    private const val TIME_BASE_ABSENT = "—"
    private const val CLOCK_OFFSET_SECONDS_THRESHOLD_MS = 100_000L

    /**
     * The Strap Hub TIME BASE panel for one link's [row] (#95, #96). Pure function of the row
     * alone: never borrows across links, never displays a unit verdict, and never displays an
     * R-R ratio without its measured window length.
     */
    fun strapTimeBaseReadout(row: LinkLedgerRecord?): StrapTimeBaseReadout {
        val offsetCell = when {
            row == null -> StrapIdentityCell(TIME_BASE_ABSENT)
            row.clockStatus != null && row.clockStatus != ClockOffsetReason.VALID -> {
                val sub = when (row.clockStatus) {
                    ClockOffsetReason.SENTINEL_ZERO_CLOCK -> "ZERO CLOCK"
                    ClockOffsetReason.SENTINEL_MAX_CLOCK -> "MAX CLOCK"
                    ClockOffsetReason.EXCESSIVE_RTT -> "RTT OVER 10 S"
                    ClockOffsetReason.NEGATIVE_RTT -> "NEGATIVE RTT"
                    ClockOffsetReason.MISSING_SEND_TIMESTAMP -> "UNPAIRED REPLY"
                    ClockOffsetReason.UNPARSABLE_FRAME -> "BAD FRAME"
                    ClockOffsetReason.VALID -> ""
                }
                StrapIdentityCell("INVALID", sub)
            }
            row.clockOffsetMs != null -> formatClockOffsetCell(row.clockOffsetMs)
            else -> StrapIdentityCell(TIME_BASE_ABSENT)
        }
        val rttCell = row?.clockRttMs?.let { StrapIdentityCell("$it MS") } ?: StrapIdentityCell(TIME_BASE_ABSENT)
        val ratio = row?.rrUnitRatio
        val windowMs = row?.rrWindowMs
        val rrCell = if (ratio != null && ratio.isFinite() && windowMs != null &&
            windowMs >= com.noop.ble.ledger.RrUnitVerifier.REPORT_WINDOW_MS
        ) {
            StrapIdentityCell(
                value = String.format(Locale.US, "%.3f", ratio),
                sub = "${windowMs / 1_000L} S",
            )
        } else {
            StrapIdentityCell(TIME_BASE_ABSENT)
        }
        return StrapTimeBaseReadout(offset = offsetCell, rtt = rttCell, rr = rrCell)
    }

    private fun formatClockOffsetCell(offsetMs: Long): StrapIdentityCell {
        if (offsetMs == 0L) return StrapIdentityCell("0 MS")
        val value = when {
            offsetMs >= CLOCK_OFFSET_SECONDS_THRESHOLD_MS -> "+${offsetMs / 1_000L} S"
            offsetMs <= -CLOCK_OFFSET_SECONDS_THRESHOLD_MS -> "${offsetMs / 1_000L} S"
            offsetMs > 0L -> "+$offsetMs MS"
            else -> "$offsetMs MS"
        }
        val sub = if (offsetMs > 0L) "STRAP BEHIND" else "STRAP AHEAD"
        return StrapIdentityCell(value, sub)
    }

    /** Pure readout for the Strap Hub Companion Presence switch row (wo-cdm, #106). */
    fun strapCompanionReadout(status: CompanionStatus, hasStrap: Boolean): StrapCompanionReadout =
        when (status) {
            CompanionStatus.OFF -> StrapCompanionReadout(
                label = "OFF",
                tone = CompanionTone.QUIET,
                checked = false,
                switchEnabled = hasStrap,
            )
            CompanionStatus.UNSUPPORTED -> StrapCompanionReadout(
                label = "UNSUPPORTED",
                tone = CompanionTone.DIM,
                checked = false,
                switchEnabled = false,
            )
            CompanionStatus.PENDING -> StrapCompanionReadout(
                label = "PENDING",
                tone = CompanionTone.PENDING,
                checked = false,
                switchEnabled = false,
            )
            CompanionStatus.ASSOCIATED -> StrapCompanionReadout(
                label = "ASSOCIATED",
                tone = CompanionTone.HELD,
                checked = true,
                switchEnabled = true,
            )
            CompanionStatus.OBSERVING -> StrapCompanionReadout(
                label = "OBSERVING",
                tone = CompanionTone.LIVE,
                checked = true,
                switchEnabled = true,
            )
            CompanionStatus.REFUSED -> StrapCompanionReadout(
                label = "REFUSED",
                tone = CompanionTone.WARN,
                checked = false,
                switchEnabled = hasStrap,
            )
        }

    const val PACKET_ROWS_PER_GROUP = 4
    const val PACKETS_NO_LINK = "NO LINK"

    /**
     * The Strap Hub PACKETS panel for one link's [inventory]. Fixed order: #100's seven types (always,
     * zero when unseen), each followed by its streams; then the other named types that were seen; then
     * unknown types; then one summary row for unknown types that did not fit. [hasLink] is false when
     * there is no link to attribute the numbers to.
     */
    fun strapPacketReadout(
        inventory: PacketInventory?,
        hasLink: Boolean,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): StrapPacketReadout {
        val inv = if (hasLink) inventory ?: PacketInventory.EMPTY else PacketInventory.EMPTY
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        fun count(n: Long) = String.format(Locale.US, "%,d", n)
        fun last(ms: Long): String {
            val at = Instant.ofEpochMilli(ms).atZone(zone)
            val fmt = if (at.toLocalDate() == today) FMT_HH_MM_SS else FMT_D_MMM
            return at.format(fmt).uppercase(Locale.US)
        }
        val rows = ArrayList<StrapPacketRow>()
        fun typeRow(type: Int, tone: PacketTone) {
            val seen = inv.types[type]
            rows += StrapPacketRow(
                type = type.toString(),
                name = PacketSensorMap.describe(type).name,
                count = count(seen?.count ?: 0L),
                last = seen?.let { last(it.lastSeenMs) } ?: "—",
                tone = if (seen == null) PacketTone.ZERO else tone,
            )
            inv.streams.entries.filter { it.key.type == type }.sortedBy { it.key }.take(PACKET_ROWS_PER_GROUP).forEach { (key, s) ->
                rows += StrapPacketRow(
                    type = "·${key.rev}",
                    name = PacketSensorMap.describeStream(key).name,
                    count = count(s.count),
                    last = last(s.lastSeenMs),
                    tone = PacketTone.VALUE,
                    child = true,
                )
            }
        }
        PacketSensorMap.INVENTORY_TYPES.forEach { typeRow(it, PacketTone.VALUE) }
        inv.types.keys.filter { PacketSensorMap.classOf(it) == PacketClass.NAMED }.sorted().forEach { typeRow(it, PacketTone.VALUE) }
        val unknown = inv.unknownTypes
        unknown.take(PACKET_ROWS_PER_GROUP).forEach { typeRow(it, PacketTone.UNKNOWN) }
        val hidden: List<PacketSeen> = unknown.drop(PACKET_ROWS_PER_GROUP).mapNotNull { inv.types[it] } + listOfNotNull(inv.overflow)
        if (hidden.isNotEmpty()) {
            val sum = hidden.reduce { a, b ->
                PacketSeen(
                    count = if (a.count > Long.MAX_VALUE - b.count) Long.MAX_VALUE else a.count + b.count,
                    firstSeenMs = minOf(a.firstSeenMs, b.firstSeenMs),
                    lastSeenMs = maxOf(a.lastSeenMs, b.lastSeenMs),
                )
            }
            // With an overflow counter the number of folded types is not known: N is then a floor.
            rows += StrapPacketRow("+${hidden.size}", "TYPES", count(sum.count), last(sum.lastSeenMs), PacketTone.UNKNOWN)
        }
        return when {
            !hasLink -> StrapPacketReadout(PACKETS_NO_LINK, PacketTone.ZERO, rows)
            inv.hasUnknown -> StrapPacketReadout(
                "UNKNOWN " + if (inv.overflow != null) "${PacketInventory.MAX_UNKNOWN_TYPES}+" else unknown.size.toString(),
                PacketTone.UNKNOWN, rows,
            )
            else -> StrapPacketReadout("${count(inv.totalFrames)} FRAMES", PacketTone.VALUE, rows)
        }
    }

    fun formatVoltageMv(mv: Int?): String =
        mv?.let { String.format(Locale.US, "%.2f V", it / 1000.0) } ?: "—"

    private fun batterySourceTag(source: String): String = when (source) {
        BatteryProvenance.EVENT -> "EVENT"
        BatteryProvenance.COMMAND -> "CMD"
        BatteryProvenance.STD_2A19 -> "2A19"
        else -> "UNKNOWN"
    }

    private fun batterySourcePriority(source: String): Int = when (source) {
        BatteryProvenance.EVENT -> 0
        BatteryProvenance.COMMAND -> 1
        BatteryProvenance.STD_2A19 -> 2
        BatteryProvenance.UNKNOWN -> 3
        else -> 4
    }

    /**
     * Pure builder for the Braun/Leica Strap Hub drain telemetry row (`SOURCE | LIVE %/HR | PASSIVE %/HR`).
     * Emits strictly terse labels, tags, and numeric values (zero prose) with stable empty cells (`—`).
     */
    fun strapDrainReadout(
        readings: List<BatterySample>,
        links: List<LinkLedgerRecord>,
        ratedHours: Double,
        nowMs: Long,
        otherLinks: List<LinkLedgerRecord> = emptyList(),
    ): StrapDrainReadout {
        val orderedNewest = readings.sortedWith(
            compareByDescending<BatterySample> { it.ts }
                .thenBy { batterySourcePriority(it.source) }
                .thenBy { it.source },
        )
        val latest = orderedNewest.firstOrNull()
        val sourceCell = if (latest == null) {
            StrapIdentityCell("UNKNOWN", "—")
        } else {
            val peerSub = orderedNewest.asSequence()
                .takeWhile { latest.ts - it.ts <= 300L }
                .filter { it.source != latest.source }
                .firstNotNullOfOrNull { peer ->
                    BatteryModeSlope.observedPct(peer)?.let { "${batterySourceTag(peer.source)} ${it.roundToInt()}%" }
                } ?: "—"
            StrapIdentityCell(batterySourceTag(latest.source), peerSub)
        }

        val ledgerStartMs = links.minOfOrNull { it.startedAtMs }
        fun interval(link: LinkLedgerRecord): LongRange =
            link.startedAtMs..(link.endedAtMs ?: nowMs).coerceAtLeast(link.startedAtMs)
        val liveLinksMs = links.filter { it.hardwareFamily == "whoop5" }.map(::interval)
        val unknownLinksMs = links.filter { it.hardwareFamily != "whoop5" }.map(::interval) + otherLinks.map(::interval)
        val byMode = BatteryModeSlope.perModeFromReadings(readings, ratedHours, liveLinksMs, ledgerStartMs, unknownLinksMs)

        fun formatModeCell(result: BatteryModeSlope.Result?): StrapIdentityCell {
            if (result == null) return StrapIdentityCell("—", "—")
            val value = result.measuredRatePctPerHour
                ?.let { String.format(Locale.US, "%.2f", it) }
                ?: "—"
            val sub = "${result.samples} · ${String.format(Locale.US, "%.1f", result.spanHours)} H"
            return StrapIdentityCell(value, sub)
        }

        return StrapDrainReadout(
            source = sourceCell,
            live = formatModeCell(byMode[AcquisitionMode.LIVE_STREAMING]),
            passive = formatModeCell(byMode[AcquisitionMode.PASSIVE_BANKING]),
        )
    }

    /** True whenever the Strap Hub should present an immediate Disconnect / Stop BLE action. */
    fun canDisconnectStrap(
        connected: Boolean,
        scanning: Boolean,
        bonded: Boolean,
        backgroundServiceActive: Boolean,
    ): Boolean = connected || scanning || bonded || backgroundServiceActive

    /**
     * Resolves day-level provenance between imported WHOOP CSV bridge history (`whoop_csv_import`)
     * and live on-device MG strap scoring (`goose_mg_live`). Imported rows win when present, matching
     * `CoreRead` / `WhoopRepository.daysMerged` merge precedence.
     */
    fun resolveDayProvenance(
        hasImportedWhoopRow: Boolean,
        hasComputedRow: Boolean,
        heroSources: List<String> = emptyList(),
    ): GooseDayProvenance? = when {
        hasImportedWhoopRow -> GooseDayProvenance.WhoopCsvImport
        hasComputedRow -> GooseDayProvenance.MgLive
        heroSources.any { it.equals("WHOOP", ignoreCase = true) } -> GooseDayProvenance.MgLive
        else -> null
    }

    /** Resolves provenance directly from a stored [DailyMetric] row's namespace (`my-whoop` vs `*-noop`). */
    fun provenanceForDailyMetric(metric: DailyMetric?): GooseDayProvenance? {
        val deviceId = metric?.deviceId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            deviceId.endsWith("-noop") -> GooseDayProvenance.MgLive
            deviceId == WhoopRepository.WHOOP_SOURCE -> GooseDayProvenance.WhoopCsvImport
            deviceId == WhoopRepository.APPLE_HEALTH_SOURCE ||
                deviceId == WhoopRepository.HEALTH_CONNECT_SOURCE ||
                deviceId == WhoopRepository.ACTIVITY_FILE_SOURCE -> null
            else -> GooseDayProvenance.WhoopCsvImport
        }
    }

    /** Exact forward rescale matching `WhoopCsvImporter` (0–21 WHOOP Day Strain -> 0–100 internal Effort). */
    fun whoopStrainToStoredEffort(strain0To21: Double): Double =
        (strain0To21.coerceIn(0.0, 21.0) * (100.0 / 21.0))

    /** Concise status summary for the WHOOP history import card in Goose Settings. */
    fun formatBridgeStatus(state: WhoopBridgeImportState): String {
        if (state.importing) return "Importing WHOOP export locally…"
        val span = if (state.earliestDay != null && state.latestDay != null) {
            "\n${state.earliestDay} – ${state.latestDay}"
        } else ""
        return when {
            state.importedWhoopCsvDays > 0 ->
                "${state.importedWhoopCsvDays} WHOOP CSV days · ${state.storedWhoopWorkouts} workouts$span"
            state.storedWhoopDays > 0 ->
                "${state.storedWhoopDays} MG Live days stored · No WHOOP CSV imported yet"
            else ->
                "Import your WHOOP .zip or .csv export locally (0–21 Strain preserved)"
        }
    }

    /** Human-readable per-table breakdown of the last WHOOP CSV import run. */
    fun formatBridgeCounts(summary: ImportSummary): String {
        if (summary.totalRows <= 0) return summary.message
        val labels = mapOf(
            "dailyMetric" to "days",
            "daily" to "days",
            "sleepSession" to "sleeps",
            "sleep" to "sleeps",
            "workout" to "workouts",
            "workouts" to "workouts",
            "journal" to "journal",
            "metricSeries" to "series",
        )
        val parts = summary.counts.entries
            .filter { it.value > 0 }
            .map { (k, v) -> "$v ${labels[k] ?: k}" }
        val span = if (summary.firstDay != null && summary.lastDay != null) {
            " · ${summary.firstDay} – ${summary.lastDay}"
        } else ""
        return if (parts.isEmpty()) summary.message else "Imported ${parts.joinToString(" · ")}$span"
    }

    /**
     * Maps continuous heart-rate points, sleep window, and workout windows onto the local wall-clock
     * day (`0f..1f`) using the actual DST-safe `dayStartSec..dayEndSec` span in [zone].
     * Never alters any `CoreRead.HeartPoint.ts` provenance.
     */
    fun mapDayCardiacTrace(
        date: LocalDate,
        zone: ZoneId,
        hrPoints: List<CoreRead.HeartPoint>,
        night: CoreRead.Night?,
        workouts: List<WorkoutRow>,
    ): GooseDayTraceMapping {
        val dayStart = date.atStartOfDay(zone).toEpochSecond()
        val dayEnd = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
        val daySpan = (dayEnd - dayStart).coerceAtLeast(1L).toFloat()
        val normalized = hrPoints
            .filter { it.ts in dayStart..dayEnd }
            .sortedBy { it.ts }
            .map { pt -> ((pt.ts - dayStart) / daySpan).coerceIn(0f, 1f) to pt.bpm }
        val sleepWin = night?.let { n ->
            val s = ((n.startTs - dayStart) / daySpan).coerceIn(0f, 1f)
            val e = ((n.endTs - dayStart) / daySpan).coerceIn(0f, 1f)
            if (e > s) s to e else null
        }
        val actWins = workouts.mapNotNull { w ->
            val s = ((w.startTs - dayStart) / daySpan).coerceIn(0f, 1f)
            val e = ((w.endTs - dayStart) / daySpan).coerceIn(0f, 1f)
            if (e > s) s to e else null
        }
        return GooseDayTraceMapping(
            dayStartSec = dayStart,
            dayEndSec = dayEnd,
            normalizedPoints = normalized,
            sleepWindow = sleepWin,
            activityWindows = actWins,
        )
    }

    /**
     * Reconciles displayed Sleep tab totals so `inBedMin` matches the bedtime-to-wake header span
     * (`(night.endTs - night.startTs) / 60.0`) whenever a night window is present, and
     * `asleepMin + awakeMin == inBedMin` with zero phantom arithmetic gap.
     */
    fun reconcileSleepBreakdown(
        night: CoreRead.Night?,
        day: CoreRead.Day?,
        summary: GooseSleepSummary?,
    ): GooseSleepBreakdown {
        val windowMin = night?.let { ((it.endTs - it.startTs) / 60.0).takeIf { span -> span > 0.0 } }
        val rawAsleep = summary?.asleepMin ?: day?.sleepMinutes
        val asleepMin = when {
            rawAsleep == null -> null
            windowMin != null -> rawAsleep.coerceIn(0.0, windowMin)
            else -> rawAsleep.coerceAtLeast(0.0)
        }
        val inBedMin = windowMin ?: summary?.inBedMin ?: asleepMin
        val deepMin = summary?.minutesByStage?.get("deep") ?: day?.deepMinutes ?: 0.0
        val remMin = summary?.minutesByStage?.get("rem") ?: day?.remMinutes ?: 0.0
        val lightMin = summary?.minutesByStage?.get("light") ?: day?.lightMinutes ?: 0.0
        val awakeMin = when {
            inBedMin != null && asleepMin != null -> (inBedMin - asleepMin).coerceAtLeast(0.0)
            else -> summary?.minutesByStage?.get("wake") ?: 0.0
        }
        val effPct = when {
            inBedMin != null && inBedMin > 0.0 && asleepMin != null ->
                ((asleepMin / inBedMin) * 100.0).coerceIn(0.0, 100.0)
            else -> (night?.efficiency ?: day?.efficiency)?.let { if (it <= 1.0) it * 100.0 else it }
        }
        return GooseSleepBreakdown(
            asleepMin = asleepMin,
            inBedMin = inBedMin,
            deepMin = deepMin,
            remMin = remMin,
            lightMin = lightMin,
            awakeMin = awakeMin,
            efficiencyPct = effPct,
        )
    }

    /**
     * Groups consecutive high-HR burst samples (`> thresholdBpm`) into contiguous segments and
     * returns strictly ONE local-maximum sample index per burst segment (no duplicate touching dots).
     */
    fun selectBurstPeakIndices(
        samples: List<Double>,
        thresholdBpm: Double = 150.0,
    ): List<Int> {
        if (samples.isEmpty()) return emptyList()
        val peaks = mutableListOf<Int>()
        var i = 0
        while (i < samples.size) {
            if (samples[i] > thresholdBpm) {
                var bestIdx = i
                var bestVal = samples[i]
                var j = i + 1
                while (j < samples.size && samples[j] > thresholdBpm) {
                    if (samples[j] > bestVal) {
                        bestVal = samples[j]
                        bestIdx = j
                    }
                    j++
                }
                peaks.add(bestIdx)
                i = j
            } else {
                i++
            }
        }
        return peaks
    }

    /**
     * Returns true ONLY on demo builds for synthetic/non-physical-strap days so Telemetry Grid can
     * plot DemoSeeder's sleep/workout-aligned HR trace while preserving real-device `CoreRead.heartRate`
     * timestamp provenance 100% verbatim on all non-demo builds and real physical straps.
     */
    fun shouldPreferDemoAlignedHr(
        isDemoBuild: Boolean,
        isStrapConnected: Boolean,
        activeStrapId: String,
        heroSource: List<String>,
        provenance: GooseDayProvenance?,
    ): Boolean {
        if (!isDemoBuild || isStrapConnected) return false
        val isRealPhysicalStrap = activeStrapId.isNotBlank() &&
            activeStrapId != DemoSeeder.WHOOP &&
            provenance == GooseDayProvenance.MgLive
        if (isRealPhysicalStrap) return false
        return provenance == GooseDayProvenance.WhoopCsvImport ||
            provenance == null ||
            heroSource.isEmpty() ||
            heroSource.any { it.equals(DemoSeeder.WHOOP, ignoreCase = true) || it.contains("demo", ignoreCase = true) } ||
            activeStrapId == DemoSeeder.WHOOP
    }

    /**
     * Computes the Y top offset for the active bar's floating tabular readout on a bar chart.
     * When `value < targetValue`, the readout is NEVER pushed above `targetLineY` (keeping e.g. `7.0h`
     * strictly below the `8h target` dashed line).
     */
    fun computeActiveBarLabelTopY(
        barTopY: Float,
        labelHeightPx: Float,
        gapAboveBarPx: Float,
        targetLineY: Float?,
        value: Double,
        targetValue: Double?,
        clearancePx: Float,
        baselineY: Float,
    ): Float {
        val idealY = (barTopY - labelHeightPx - gapAboveBarPx).coerceAtLeast(0f)
        if (targetLineY == null || targetValue == null) return idealY
        val overlapsTarget = (idealY <= targetLineY + clearancePx) &&
            (idealY + labelHeightPx >= targetLineY - clearancePx)
        if (!overlapsTarget) return idealY
        return if (value >= targetValue) {
            val aboveTarget = targetLineY - labelHeightPx - clearancePx
            if (aboveTarget >= 0f) aboveTarget else idealY
        } else {
            val belowTarget = targetLineY + clearancePx
            belowTarget.coerceAtMost(
                (barTopY + gapAboveBarPx).coerceAtMost((baselineY - labelHeightPx).coerceAtLeast(0f)),
            )
        }
    }
}

// =============================================================================
// 24-HOUR USER RHYTHM (MORNING / DAYTIME / EVENING EYE-FLOW SLOT)
// =============================================================================

enum class GooseRhythmPhase(val kicker: String) {
    Morning("Morning"),
    Daytime("Daytime"),
    Evening("Evening"),
}

enum class GooseRhythmAction {
    OpenJournal,
    LogActivity,
    OpenSleep,
}

data class GooseRhythmPrompt(
    val phase: GooseRhythmPhase,
    val kicker: String,
    val title: String,
    val detail: String,
    val actionLabel: String?,
    val action: GooseRhythmAction?,
)

/**
 * Pure, deterministic 24-hour user rhythm resolver driving ONE calm contextual focus strip
 * directly below Today's autonomic strip without disturbing the core vertical spine.
 *
 * Returns null on historical days or when today's daytime strain is already inside the optimal band.
 */
object GooseDailyRhythm {

    fun phaseForHour(hourOfDay: Int): GooseRhythmPhase {
        val h = ((hourOfDay % 24) + 24) % 24
        return when (h) {
            in 5..10 -> GooseRhythmPhase.Morning
            in 11..19 -> GooseRhythmPhase.Daytime
            else -> GooseRhythmPhase.Evening
        }
    }

    fun resolve(
        hourOfDay: Int,
        day: CoreRead.Day?,
        journalCount: Int,
        @Suppress("UNUSED_PARAMETER") caffeineResidualMg: Double? = null,
        isToday: Boolean = true,
    ): GooseRhythmPrompt? {
        if (!isToday) return null
        val phase = phaseForHour(hourOfDay)
        return when (phase) {
            GooseRhythmPhase.Morning -> {
                if (journalCount <= 0) {
                    GooseRhythmPrompt(
                        phase = phase,
                        kicker = phase.kicker,
                        title = "Morning check-in",
                        detail = "Morning · Log daily journal",
                        actionLabel = "JOURNAL",
                        action = GooseRhythmAction.OpenJournal,
                    )
                } else {
                    val target = GooseLogic.strainTargetBand(day?.charge)
                    val band = "${GooseLogic.formatStrain(target.min)}–${GooseLogic.formatStrain(target.max)}"
                    GooseRhythmPrompt(
                        phase = phase,
                        kicker = phase.kicker,
                        title = "Target $band strain",
                        detail = "Morning · Overnight complete",
                        actionLabel = null,
                        action = null,
                    )
                }
            }
            GooseRhythmPhase.Daytime -> {
                val target = GooseLogic.strainTargetBand(day?.charge)
                val strain = GooseLogic.effortToWhoopStrain(day?.effort)
                val band = "${GooseLogic.formatStrain(target.min)}–${GooseLogic.formatStrain(target.max)}"
                // Collapse quietly when already inside today's optimal target band
                if (strain != null && strain >= target.min && strain <= target.max) {
                    return null
                }
                val current = GooseLogic.formatStrain(strain)
                val title = if (strain != null && strain > target.max) {
                    "Above $band target"
                } else {
                    "Below $band target"
                }
                GooseRhythmPrompt(
                    phase = phase,
                    kicker = phase.kicker,
                    title = title,
                    detail = "Daytime · $current of $band strain",
                    actionLabel = null,
                    action = null,
                )
            }
            GooseRhythmPhase.Evening -> {
                val needMin = if (day?.sleepMinutes != null && day.rest != null && day.rest > 10.0) {
                    (day.sleepMinutes / (day.rest / 100.0)).coerceIn(360.0, 600.0)
                } else {
                    480.0
                }
                val needText = "${GooseLogic.formatDurationMinutes(needMin)} needed"
                GooseRhythmPrompt(
                    phase = phase,
                    kicker = phase.kicker,
                    title = needText,
                    detail = "Evening · Wind down",
                    actionLabel = "SLEEP",
                    action = GooseRhythmAction.OpenSleep,
                )
            }
        }
    }
}

// =============================================================================
// UNIFIED BEHAVIORAL ERROR, OFFLINE & EMPTY-STATE PRIORITY MATRIX
// =============================================================================

sealed interface GooseBehavioralBanner {
    data object SafeModeActive : GooseBehavioralBanner
    data object DayZeroEmpty : GooseBehavioralBanner
    data object BluetoothOff : GooseBehavioralBanner
    data class StaleSync(val hoursAgo: Long) : GooseBehavioralBanner
    data object BatteryRestricted : GooseBehavioralBanner
    data object Healthy : GooseBehavioralBanner
}

data class GooseBannerInputs(
    val safeModeActive: Boolean,
    val storedDayCount: Int,
    val hasPairedStrap: Boolean,
    val isDemo: Boolean,
    val bluetoothOff: Boolean,
    val lastSyncSec: Long?,
    val nowSec: Long,
    val batteryRestricted: Boolean,
)

/**
 * Priority-ordered behavioral health resolver emitting at most ONE calm inline state strip at
 * the top of Today (vanishing completely when [GooseBehavioralBanner.Healthy]).
 *
 * Priority: SafeModeActive > DayZeroEmpty > BluetoothOff > StaleSync (>12h) > BatteryRestricted > Healthy.
 */
object GooseBehavioralBannerResolver {
    const val STALE_SYNC_THRESHOLD_SEC: Long = 12L * 3600L

    fun resolve(inputs: GooseBannerInputs): GooseBehavioralBanner = when {
        inputs.safeModeActive -> GooseBehavioralBanner.SafeModeActive
        inputs.storedDayCount <= 0 && !inputs.hasPairedStrap && !inputs.isDemo -> GooseBehavioralBanner.DayZeroEmpty
        inputs.hasPairedStrap && inputs.bluetoothOff -> GooseBehavioralBanner.BluetoothOff
        inputs.hasPairedStrap &&
            inputs.lastSyncSec != null &&
            inputs.lastSyncSec > 0L &&
            (inputs.nowSec - inputs.lastSyncSec) > STALE_SYNC_THRESHOLD_SEC -> {
            GooseBehavioralBanner.StaleSync(hoursAgo = ((inputs.nowSec - inputs.lastSyncSec) / 3600L).coerceAtLeast(12L))
        }
        inputs.hasPairedStrap && inputs.batteryRestricted -> GooseBehavioralBanner.BatteryRestricted
        else -> GooseBehavioralBanner.Healthy
    }
}
