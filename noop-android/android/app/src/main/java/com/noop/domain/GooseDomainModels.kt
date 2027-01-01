package com.noop.domain

import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreRead
import java.time.LocalDate
import java.util.Locale

internal const val BREATHS_PER_MIN_UNIT = "br/min"
internal const val SEVEN_DAY_BASELINE_LABEL = "vs prior 7d"
internal const val LOCAL_BACKUP_FILE_SUFFIX = ".noopbak"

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

/** Honest day-level provenance distinguishing 900-day WHOOP CSV bridge rows from live MG strap scoring. */
enum class GooseDayProvenance(val storageKey: String, val badgeLabel: String) {
    WhoopCsvImport("whoop_csv_import", "WHOOP CSV Import"),
    MgLive("goose_mg_live", "MG Live"),
}

/** UI state for Goose Settings -> Import WHOOP History (900-Day Bridge). */
data class WhoopBridgeImportState(
    val importing: Boolean = false,
    val lastSummary: com.noop.data.ImportSummary? = null,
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
 * Local-day cardiac trace coordinates (`0f..1f` over `dayStartSec..dayEndSec` in [java.time.ZoneId])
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
 * Pure stage totals summary over a [CoreRead.Night].
 */
data class GooseSleepSummary(
    val asleepMin: Double,
    val inBedMin: Double,
    val minutesByStage: Map<String, Double>,
) {
    companion object {
        private fun normalizeStageKey(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
            "awake", "wake" -> "wake"
            "light" -> "light"
            "deep", "sws" -> "deep"
            "rem" -> "rem"
            "asleep" -> "asleep"
            else -> "unknown"
        }

        fun of(night: CoreRead.Night): GooseSleepSummary {
            val byStage = linkedMapOf("wake" to 0.0, "light" to 0.0, "deep" to 0.0, "rem" to 0.0, "unknown" to 0.0)
            if (night.minutes != null) {
                night.minutes.forEach { (k, v) ->
                    val key = normalizeStageKey(k)
                    byStage[key] = (byStage[key] ?: 0.0) + v.coerceAtLeast(0.0)
                }
                // The legacy minutes DTO has no unknown bucket; recover only that bucket from timed stages.
                byStage["unknown"] = night.stages.sumOf { stage ->
                    if (normalizeStageKey(stage.stage) == "unknown") {
                        (stage.end - stage.start).coerceAtLeast(0L) / 60.0
                    } else {
                        0.0
                    }
                }
            } else if (night.stages.isNotEmpty()) {
                night.stages.forEach { st ->
                    val mins = (st.end - st.start).coerceAtLeast(0L) / 60.0
                    val key = normalizeStageKey(st.stage)
                    byStage[key] = (byStage[key] ?: 0.0) + mins
                }
            }
            val asleep = (byStage["light"] ?: 0.0) + (byStage["deep"] ?: 0.0) +
                (byStage["rem"] ?: 0.0) + (byStage["asleep"] ?: 0.0)
            val spanMin = ((night.endTs - night.startTs).coerceAtLeast(0L)) / 60.0
            val sumAll = byStage.values.sum()
            val inBed = if (spanMin > 0.0) spanMin else sumAll
            return GooseSleepSummary(
                asleepMin = asleep,
                inBedMin = inBed,
                minutesByStage = byStage,
            )
        }
    }
}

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

internal typealias StrapIdentityValue = StrapIdentityCell
/** One Strap Hub identity cell: the reading, and the short line under it. */
data class StrapIdentityCell(val value: String, val sub: String = "")

/** How a PACKETS row or its trailing readout is toned. */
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

/** `Thu 3 Dec`. The year is added when the day is more than six months from [today]; pass `today = null` to always show it. */
internal fun formatDayLabel(day: LocalDate, today: LocalDate? = GooseSessionClocks.current().capture().civilDate): String =
    GooseFormatter.shortDate(day, today ?: LocalDate.ofEpochDay(0))

/** `3 Dec`, for a range end or a tight label. */
internal fun formatShortDayLabel(day: LocalDate): String = GooseFormatter.axisDate(day)

/** Resolves a compound ID or alias against [catalog] to its canonical ID. */
fun resolveCanonicalCompoundId(
    rawId: String?,
    catalog: List<PkCompoundSpec> = ClinicalCatalog.ALL,
): String? {
    val trimmed = rawId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return ClinicalCatalog.findByIdOrAlias(catalog, trimmed)?.id ?: trimmed
}

/** Human-first compound name ("Alcohol" for Ethanol, strips parenthetical catalog qualifiers). */
fun formatCompoundDisplayName(compoundId: String, rawName: String): String {
    if (compoundId.equals(ClinicalCatalog.ETHANOL.id, ignoreCase = true) ||
        rawName.equals("Ethanol", ignoreCase = true) ||
        rawName.startsWith("Ethanol ", ignoreCase = true)
    ) {
        return "Alcohol"
    }
    return rawName.substringBefore(" (").trim().ifEmpty { rawName }
}
