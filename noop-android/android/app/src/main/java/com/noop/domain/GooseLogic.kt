package com.noop.domain

import com.noop.analytics.AcquisitionMode
import com.noop.analytics.BatteryModeSlope
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.twin.SchmittHysteresisResolver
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
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.stability.HealthCheckId
import com.noop.stability.HealthCheckItem
import com.noop.stability.HealthStatus
import com.noop.stability.SystemHealthReport
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure formatting, tiering, and telemetry math helpers (zero Android framework or Compose UI dependency
 * so every rule is unit-tested under JVM).
 */
object GooseLogic {

    private val FMT_MMM_D: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)
    private val FMT_HH_MM_SS: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    private val FMT_MMM_D_HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d HH:mm", Locale.US)

    fun recoveryTier(charge: Double?): RecoveryTier = when {
        charge == null -> RecoveryTier.Calibrating
        charge >= SchmittHysteresisResolver.GREEN_CHARGE_ENTER_PCT -> RecoveryTier.High
        charge >= SchmittHysteresisResolver.LOW_CHARGE_ENTER_PCT -> RecoveryTier.Medium
        else -> RecoveryTier.Low
    }

    /** `7h 5m`, `8h`, `40 min` */
    fun formatDurationMinutes(minutes: Double?): String =
        minutes?.takeIf { it >= 0.0 }?.let { GooseFormatter.duration(it).text } ?: GooseFormatter.noValue

    /** `91 ms` */
    fun formatHrvMs(hrv: Double?): String = hrv?.let { GooseFormatter.hrv(it).text } ?: GooseFormatter.noValue

    /** `53 bpm` */
    fun formatBpm(bpm: Int?): String = bpm?.let { GooseFormatter.heartRate(it.toDouble()).text } ?: GooseFormatter.noValue

    /** Exact inverse of NOOP's 0–100 Effort storage (`UnitFormat.EFFORT_SCALE_FACTOR = 21.0 / 100.0`). */
    const val EFFORT_TO_WHOOP_FACTOR: Double = UnitFormatter.EFFORT_SCALE_FACTOR

    /**
     * The one rule for a day's or a session's load. Read it before passing an effort or a strain anywhere.
     *
     * - **Stored: Effort, 0 to 100.** The store keeps the load as NOOP's Effort: `DailyMetric.strain`,
     *   `WorkoutRow.strain`, `CoreRead.Day.effort` (today: max(live, stored)), the core's `CoreRead.Metric.Effort`
     *   series, `CoreWorkoutEffort`'s `effort.value` and the live session's `liveStrain`. The names say "strain";
     *   the scale is Effort.
     * - **Shown and compared: Strain, 0 to 21.** Every screen prints WHOOP's Strain, and every rule that judges a
     *   day compares on it: the strain target bands, `HIGH_STRAIN` at 16, the twin's 14.5 and 16.5, the Pond's rest
     *   rule (`ActivityUnlockLedger.MAX_REST_HONORED_STRAIN = 8.0`), the workout verifier's 8.0, the radar's 14.
     * - **Convert once, at the boundary where the stored value leaves the data layer**, with this function (stored
     *   to shown) or [whoopStrainToStoredEffort] (a 0 to 21 seed or import to stored). A value already on 0 to 21
     *   (the golden fixtures, the sample's `SampleDayRecord.effort` seed, the demo PK summaries) is never converted
     *   again. The boundaries that convert today, each held by value in `StrainScaleBoundaryTest`: Today's tile
     *   (`TodayDialSources.liveMetrics`), the twin (`assembleGooseTwinSignalSnapshot`), the PK day summary
     *   (`pkDaySummaryOf`), the Journal's day summaries (`JournalStore.daySummaryOf`), the Pond's series
     *   (`GooseStoreGateway.pondStrainSeries`), the Strain week (`buildNamedWeek`, `strainWeekWorkoutStrain`), Trends'
     *   baselines and peak strain (`GooseBaselines.weekBefore`, `workoutHistory`), the session resolver
     *   ([resolveSessionStrain21]), the dose detail's workout rows, the strain-target notifier and the radar's prior
     *   strain. Trends' daily series (`loadRawPoints`) and the live workout screen convert the same way.
     * - The twin's unlock-ledger rows are boundaries that convert too: `todayTwinGearRecord` (its `dayStrain`, with
     *   this function) and the two `ArchiveWorkoutInput` constructions, Today's twin (`toArchiveWorkoutInput`) and the
     *   Pond (`assemblePondUnlockInputsPure`), both through [resolveSessionStrain21].
     *
     * × 21/100, clamped to 0…21; null stays null. The iPhone's `GooseLiveInputs.whoopStrain(fromEffort:)` is the same.
     */
    fun effortToWhoopStrain(storedEffort: Double?): Double? =
        storedEffort?.let { (it * EFFORT_TO_WHOOP_FACTOR).coerceIn(0.0, 21.0) }

    fun formatStrain(strain0To21: Double?): String =
        strain0To21?.let { GooseFormatter.strain(it.coerceIn(0.0, 21.0)).text } ?: GooseFormatter.noValue

    fun formatStrainFromEffort(storedEffort: Double?): String =
        formatStrain(effortToWhoopStrain(storedEffort))

    /**
     * Canonical workout session strain on the 0..21 WHOOP scale.
     * [WorkoutRow.strain] stores 0..100 Effort; Today, Day Clock, Strain Day, and Workout Detail
     * share this single resolver so session strain never diverges across surfaces.
     */
    fun resolveSessionStrain21(workout: WorkoutRow): Double? =
        workout.strain?.takeIf { it.isFinite() }?.let(::effortToWhoopStrain)

    fun formatSessionStrain(workout: WorkoutRow): String? =
        resolveSessionStrain21(workout)?.let(::formatStrain)

    fun formatPercent(value: Double?): String =
        value?.let { GooseFormatter.percent(it.coerceIn(0.0, 100.0)).text } ?: GooseFormatter.noValue

    fun formatRespRate(rpm: Double?): String =
        rpm?.let { GooseFormatter.breathing(it).text } ?: GooseFormatter.noValue

    /** `+8 ms`, `−4 bpm`, `0 ms`: what changed, in the [unit] given. */
    fun formatSignedDelta(value: Double?, baseline: Double?, decimals: Int = 0, unit: String = ""): String? {
        if (value == null || baseline == null) return null
        val diff = value - baseline
        if (!diff.isFinite()) return null
        // A difference never changes its unit, so its number can stand beside the unit given here.
        val number = GooseFormatter.difference(diff, decimals, against = "").parts[0].number
        return number + when {
            unit.isEmpty() -> ""
            unit == "%" -> "%"
            else -> " $unit"
        }
    }

    /** Pluralized session counter for Layer B headers (`1 SESSION` vs `2 SESSIONS`). */
    fun formatSessionCount(count: Int): String = if (count == 1) "1 SESSION" else "$count SESSIONS"

    /** `Sun 22 Nov` */
    fun formatDaySectionTitle(date: LocalDate, today: LocalDate): String = GooseFormatter.shortDate(date, today)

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
            crit > 0 -> "$total checks, $crit critical"
            warn == 1 -> "$total checks, 1 warning"
            warn > 1 -> "$total checks, $warn warnings"
            else -> "$total checks, all OK"
        }
    }

    fun formatDbStorageSummary(item: HealthCheckItem, dbMb: Double, freeMb: Double): String =
        if (item.id == HealthCheckId.DB_INTEGRITY_STORAGE && item.status == HealthStatus.OK)
            formatDbStorageSummary(dbMb, freeMb)
        else item.summary

    fun formatDbStorageSummary(dbMb: Double, freeMb: Double): String =
        "${formatStorageMb(dbMb)} DB, ${formatStorageMb(freeMb)} free"

    /** Visual dot severity for System Health rows: unpaired strap / BT off stays neutral, never green OK. */
    fun systemHealthDotTone(item: HealthCheckItem): GooseHealthDotTone {
        if (item.summary == NOT_IN_SAMPLE) return GooseHealthDotTone.Neutral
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
        formattedValue?.replace(" %", "%")?.replace("Δ°", "°") ?: GooseFormatter.noValue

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

    /** `Tue 24 Nov`. Nothing in the app calls it any more. */
    fun formatDatePill(date: LocalDate, today: LocalDate): String = GooseFormatter.shortDate(date, today)

    /** `Tue 24 Nov` */
    fun formatEditorialDate(date: LocalDate, today: LocalDate): String = GooseFormatter.shortDate(date, today)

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
    fun calmReadinessNote(day: CoreRead.Day?, hasBaseline: Boolean = false): String {
        val target = CoreRead.StrainTarget.ofRecovery(day?.charge)
            ?: return if (hasBaseline) "No strap data for this day" else "Wear your strap overnight to calibrate baseline."
        val band = "${formatStrain(target.low)}–${formatStrain(target.high)}"
        return when (recoveryTier(day?.charge)) {
            RecoveryTier.High -> "Primed for load · Optimal strain $band"
            RecoveryTier.Medium -> "Steady baseline · Optimal strain $band"
            RecoveryTier.Low -> "Prioritize recovery · Keep strain below ${formatStrain(target.high)}"
            RecoveryTier.Calibrating -> if (hasBaseline) "No strap data for this day" else "Wear your strap overnight to calibrate baseline."
        }
    }

    /** Quiet inline provenance caption (no loud border pill). */
    fun formatQuietProvenance(provenance: GooseDayProvenance?): String = when (provenance) {
        GooseDayProvenance.WhoopCsvImport -> "WHOOP CSV baseline · Local"
        GooseDayProvenance.MgLive -> "MG Live · Local"
        null -> "Local store"
    }

    /** `Synced 20:40`, `Synced Mon 21 Dec`, `Not synced yet` */
    fun formatRelativeSync(lastSyncSec: Long?, nowSec: Long = GooseSessionClocks.current().nowSec()): String =
        GooseFormatter.synced(lastSyncSec?.takeIf { it > 0L }, nowSec, GooseSessionClocks.current().zone)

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
            if (hrvDelta != null) add("HRV $hrvDelta $SEVEN_DAY_BASELINE_LABEL")
            if (rhrDelta != null) add("RHR $rhrDelta $SEVEN_DAY_BASELINE_LABEL")
        }
        return if (signals.isEmpty()) lead else "$lead ${signals.joinToString(" · ")}."
    }

    /** Spike-suppressed held peak HR, omitted when null (never `0 bpm`). */
    fun formatPeakHeld(peakHeld: Int?): String? = peakHeld?.let(::formatBpm)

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

    /** Analytics-only active workout window (`17:05 to 18:10`), emitted only when trimmed. */
    fun formatTrimWindow(
        trim: com.noop.analytics.WorkoutTrim.Result?,
        zone: ZoneId = GooseSessionClocks.current().zone,
    ): String? {
        if (trim == null || !trim.trimmed) return null
        return GooseFormatter.timeRange(trim.start, trim.end, zone)
    }

    /** Coverage percentage (`"43%"`), emitted only when [lowCoverage] is true and [coverage] is known. */
    fun formatCoveragePercent(coverage: Double?, lowCoverage: Boolean): String? {
        if (!lowCoverage || coverage == null || !coverage.isFinite()) return null
        return formatPercent(coverage * 100.0)
    }

    /** A source label is shared by tracked and retroactive workouts; require the acknowledged Stop. */
    fun matchesTrackedStop(row: WorkoutRow, stop: WorkoutRow?): Boolean =
        stop != null && row.source == stop.source && row.deviceId == stop.deviceId &&
            row.sport == stop.sport && row.startTs == stop.startTs && row.endTs == stop.endTs

    const val IDENTITY_UNRESOLVED = "Unresolved"
    private const val IDENTITY_UNREADABLE = "The record of links cannot be read now"
    const val IDENTITY_NOT_READ = "Not read on this link"
    const val IDENTITY_DECLINED = "Strap declined the read"

    fun strapIdentityReadout(
        row: LinkLedgerRecord?,
        capability: FirmwareCapabilityRecord?,
        live: LiveState,
        firmwareChange: LinkLedgerRecord? = row?.takeIf { it.firmwareChangedFrom != null },
        zone: ZoneId = GooseSessionClocks.current().zone,
        /** The record of past links could not be read. That is not "never linked". Pass no [row] with it. */
        unreadable: Boolean = false,
    ): StrapIdentityReadout {
        val declined = row?.disState == LinkIdentity.DIS_REFUSED
        val unread = if (declined) IDENTITY_DECLINED else IDENTITY_NOT_READ
        fun day(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).format(FMT_MMM_D)

        val model = when {
            unreadable -> StrapIdentityCell(IDENTITY_UNRESOLVED, IDENTITY_UNREADABLE)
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
            unreadable -> StrapIdentityCell(IDENTITY_UNRESOLVED, IDENTITY_UNREADABLE)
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
                "Last seen ${at.format(FMT_MMM_D_HH_MM)}"
            },
        )
    }

    private const val TIME_BASE_ABSENT = "—"
    private const val CLOCK_OFFSET_SECONDS_THRESHOLD_MS = 100_000L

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

    /** Pure readout for the Strap Hub & Settings Companion Presence switch row. */
    fun strapCompanionReadout(status: CompanionStatus, hasStrap: Boolean): StrapCompanionReadout =
        when (status) {
            CompanionStatus.OFF -> StrapCompanionReadout(
                label = "Wakes app when your strap comes in range",
                tone = CompanionTone.QUIET,
                checked = false,
                switchEnabled = hasStrap,
            )
            CompanionStatus.UNSUPPORTED -> StrapCompanionReadout(
                label = "Not supported on this phone",
                tone = CompanionTone.DIM,
                checked = false,
                switchEnabled = false,
            )
            CompanionStatus.PENDING -> StrapCompanionReadout(
                label = "Waiting for system confirmation",
                tone = CompanionTone.PENDING,
                checked = false,
                switchEnabled = false,
            )
            CompanionStatus.ASSOCIATED -> StrapCompanionReadout(
                // What the user chose stands and is tried again at each start. It is not shown as done, and a tap tries now.
                label = "On, but the phone does not watch for this strap. Tap to try again.",
                tone = CompanionTone.WARN,
                checked = false,
                switchEnabled = true,
            )
            CompanionStatus.OBSERVING -> StrapCompanionReadout(
                label = "Active · watching for strap in range",
                tone = CompanionTone.LIVE,
                checked = true,
                switchEnabled = true,
            )
            CompanionStatus.REFUSED -> StrapCompanionReadout(
                label = "Permission declined",
                tone = CompanionTone.WARN,
                checked = false,
                switchEnabled = hasStrap,
            )
        }

    const val PACKET_ROWS_PER_GROUP = 4
    const val PACKETS_NO_LINK = "NO LINK"

    /** The record of past links could not be read: no count is stated, and none is called zero. */
    val PACKETS_UNREADABLE = StrapPacketReadout("CANNOT BE READ NOW", PacketTone.ZERO, emptyList())

    fun strapPacketReadout(
        inventory: PacketInventory?,
        hasLink: Boolean,
        nowMs: Long,
        zone: ZoneId = GooseSessionClocks.current().zone,
    ): StrapPacketReadout {
        val inv = if (hasLink) inventory ?: PacketInventory.EMPTY else PacketInventory.EMPTY
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        fun count(n: Long) = String.format(Locale.US, "%,d", n)
        fun last(ms: Long): String {
            val at = Instant.ofEpochMilli(ms).atZone(zone)
            val fmt = if (at.toLocalDate() == today) FMT_HH_MM_SS else FMT_MMM_D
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
        else -> "—"
    }

    private fun batterySourcePriority(source: String): Int = when (source) {
        BatteryProvenance.EVENT -> 0
        BatteryProvenance.COMMAND -> 1
        BatteryProvenance.STD_2A19 -> 2
        BatteryProvenance.UNKNOWN -> 3
        else -> 4
    }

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
            StrapIdentityCell("—", "—")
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

    /**
     * Exact forward rescale matching `WhoopCsvImporter` (0–21 WHOOP Day Strain -> 0–100 internal Effort): the inverse of
     * [effortToWhoopStrain], for a 0 to 21 value that is about to be stored or to stand in for a stored one (an import,
     * a sample seed). The rule is on [effortToWhoopStrain].
     */
    fun whoopStrainToStoredEffort(strain0To21: Double): Double =
        (strain0To21.coerceIn(0.0, 21.0) * (100.0 / 21.0))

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
        // Time in bed is what a night's start and end hold. Totals hold neither, so they have none.
        val inBedMin = windowMin ?: summary?.inBedMin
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

    fun withReconciledSleep(day: CoreRead.Day?, night: CoreRead.Night?): CoreRead.Day? {
        if (day == null || night == null) return day
        val asleep = reconcileSleepBreakdown(night, day, GooseSleepSummary.of(night)).asleepMin ?: return day
        return day.copy(sleepMinutes = asleep)
    }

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
