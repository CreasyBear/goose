package com.noop.ui.glossary

import com.noop.domain.GooseSessionClocks
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeProvenanceState
import com.noop.analytics.FusionSource
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.PkProvenanceTier
import java.util.Locale

enum class GooseDataSourceKind { PRIMARY_STRAP, IMPORTED_HISTORY, HEALTH_CONNECT, MODEL_ESTIMATE, USER_EDITED }

/** The quiet source grammar (END-STATE §2.2): strap data is silent, four human labels otherwise. Pure Kotlin. */
object GooseSourceLabel {

    /** Page-footer label, shown once per page. Null for the primary strap: normal strap data prints no source. */
    fun footerLabel(kind: GooseDataSourceKind): String? = when (kind) {
        GooseDataSourceKind.PRIMARY_STRAP -> null
        GooseDataSourceKind.IMPORTED_HISTORY -> "Imported"
        GooseDataSourceKind.HEALTH_CONNECT -> "Health Connect"
        GooseDataSourceKind.MODEL_ESTIMATE -> "Estimated"
        GooseDataSourceKind.USER_EDITED -> "Edited"
    }

    /**
     * What a page says about whose score it shows, the same on both phones: the source when it is not the strap, or when
     * the day holds a second score ([alsoFrom]). The strap's score alone says nothing, and so does a measurement.
     * [device] names an "otherDevice". A score shown while Goose's own are [beingWorkedOut] says so beside it; a trend's
     * point does not carry that word.
     */
    fun scoreSource(source: String?, alsoFrom: String?, device: String?, beingWorkedOut: Boolean): String? {
        val named = when (source) {
            "strap" -> "From your strap".takeIf { alsoFrom != null }
            "imported" -> "Imported from WHOOP"
            "otherDevice" -> device?.let { "From $it" }
            else -> null
        }
        if (source == null || !beingWorkedOut) return named
        val waiting = GooseMissing.BeingWorkedOut.text
        return named?.let { "$it \u00B7 ${waiting.lowercase(Locale.US)}" } ?: waiting
    }

    /** Suffix for an inline value or chart call-out. Only a modelled value carries one. */
    fun inlineSuffix(kind: GooseDataSourceKind): String? =
        if (kind == GooseDataSourceKind.MODEL_ESTIMATE) "est." else null

    /** When data was last saved: `Synced 20:40`, `Synced Mon 21 Dec`, `Not synced yet`. */
    fun formatSyncRecency(lastSyncEpochSec: Long?, nowEpochSec: Long, batteryPct: Int?): String {
        val synced = GooseFormatter.synced(lastSyncEpochSec?.takeIf { it > 0L }, nowEpochSec, GooseSessionClocks.current().zone)
        return if (batteryPct == null) synced else "$synced, ${GooseFormatter.percent(batteryPct.coerceIn(0, 100).toDouble()).text}"
    }

    /**
     * When the strap's history was last read. A look that cleared nothing on the strap ([peekEpochSec], the newer one) is
     * `Peeked 20:40` and never a sync. While nobody has read the two yet ([isRead] false), it says that and not "Not synced yet".
     */
    fun formatHistoryRecency(syncEpochSec: Long?, peekEpochSec: Long?, nowEpochSec: Long, isRead: Boolean = true): String {
        if (!isRead && syncEpochSec == null && peekEpochSec == null) return "Reading the last sync"
        val peek = peekEpochSec?.takeIf { it > 0L && it >= (syncEpochSec ?: 0L) } ?: return formatSyncRecency(syncEpochSec, nowEpochSec, null)
        return "Peeked" + GooseFormatter.synced(peek, nowEpochSec, GooseSessionClocks.current().zone).removePrefix("Synced")
    }

    /** The same as [formatSyncRecency]. An import is not a sync, so with no sync it says `Not synced yet`. */
    @Suppress("UNUSED_PARAMETER")
    fun formatSyncOrImportStatus(
        lastSyncEpochSec: Long?,
        nowEpochSec: Long,
        isImported: Boolean = false,
        fallbackTimeLabel: String? = null,
        batteryPct: Int? = null,
    ): String = formatSyncRecency(lastSyncEpochSec, nowEpochSec, batteryPct)

    /**
     * What stands in for a sync when there never was one. It still has its old words: `GooseFormatter.source` needs to know
     * which import it was, and [isImported] does not say.
     */
    fun formatLocalHistoryOfflineNote(
        lastSyncEpochSec: Long?,
        hasLocalHistory: Boolean,
        isImported: Boolean,
        latestDayLabel: String? = null,
    ): String? = when {
        lastSyncEpochSec != null && lastSyncEpochSec > 0L -> null
        !hasLocalHistory -> null
        isImported -> "Offline · imported"
        !latestDayLabel.isNullOrBlank() -> "Offline · $latestDayLabel"
        else -> "Offline · local"
    }

    /** A workout with no heart rate and no strain was typed in by hand. NaN strain counts as none. */
    fun workoutManualNoHrNote(hasHr: Boolean, strain: Double?): String? =
        if (!hasHr && !((strain ?: 0.0) > 0.0)) "Manual entry · no heart rate" else null

    /**
     * Day-level owner of a daily row: its `deviceId` or stored day-provenance key. A strap's own id owns
     * imported history; its on-device computed sibling is the strap itself. Not for sleep sessions, whose
     * rows sit under the strap id either way: use [fromSleepSession].
     */
    fun fromDaySource(rawSource: String?): GooseDataSourceKind {
        val source = rawSource?.trim()?.lowercase(Locale.US).orEmpty()
        return when {
            source.isEmpty() -> GooseDataSourceKind.PRIMARY_STRAP
            source.endsWith(COMPUTED_SUFFIX) || source == LIVE_DAY_KEY || source == FusionSource.LOCAL_CACHE.id ||
                source in PHONE_SENSOR_KEYS -> GooseDataSourceKind.PRIMARY_STRAP
            source == FusionSource.HEALTH_CONNECT.id -> GooseDataSourceKind.HEALTH_CONNECT
            else -> GooseDataSourceKind.IMPORTED_HISTORY
        }
    }

    fun fromChargeProvenance(prov: ChargeProvenance?): GooseDataSourceKind =
        when (prov?.state?.let(ChargeProvenanceState::fromWire)) {
            ChargeProvenanceState.IMPORTED -> GooseDataSourceKind.IMPORTED_HISTORY
            ChargeProvenanceState.EXTERNAL -> GooseDataSourceKind.HEALTH_CONNECT
            else -> GooseDataSourceKind.PRIMARY_STRAP
        }

    /**
     * [tierName] is a `PkProvenanceTier` name. Every modelled curve is an estimate, a personal half-life
     * included; no tier means no curve was modelled, so nothing is claimed.
     */
    fun fromPkProvenance(tierName: String?): GooseDataSourceKind =
        if (tierName.isNullOrBlank()) GooseDataSourceKind.PRIMARY_STRAP else GooseDataSourceKind.MODEL_ESTIMATE

    /** Footer for a dose curve: says when the half-life is the user's own. Null when no curve was modelled. */
    fun pkFooterLabel(tierName: String?): String? = when (tierName?.trim().orEmpty()) {
        "" -> null
        PkProvenanceTier.USER_OVERRIDE.name, PkProvenanceTier.USER_CUSTOM.name -> "Estimated · custom half-life"
        else -> "Estimated"
    }

    /** An edit is the more specific fact about a night, so it wins over where the night came from. */
    fun fromSleepSession(isImported: Boolean, isEdited: Boolean): GooseDataSourceKind = when {
        isEdited -> GooseDataSourceKind.USER_EDITED
        isImported -> GooseDataSourceKind.IMPORTED_HISTORY
        else -> GooseDataSourceKind.PRIMARY_STRAP
    }

    /** Footer for a night, which can be both imported and edited. Null for an untouched strap night. */
    fun sleepFooterLabel(isImported: Boolean, isEdited: Boolean): String? = when {
        isImported && isEdited -> "Imported · Edited"
        isImported -> "Imported"
        isEdited -> "Edited"
        else -> null
    }

    /** Maps a dose's [DoseSourceKind] and edit state into the strict 4-state provenance grammar. */
    fun fromDoseSource(kind: DoseSourceKind, userModified: Boolean = false): GooseDataSourceKind = when {
        userModified -> GooseDataSourceKind.USER_EDITED
        kind == DoseSourceKind.FOOD_LOG_ESTIMATED -> GooseDataSourceKind.MODEL_ESTIMATE
        kind == DoseSourceKind.FOOD_LOG_MEASURED -> GooseDataSourceKind.IMPORTED_HISTORY
        else -> GooseDataSourceKind.PRIMARY_STRAP
    }

    /** Human label for a dose row (null when normal manual/scheduled entry; "Estimated" / "Imported" / "Edited" otherwise). */
    fun doseSourceLabel(kind: DoseSourceKind, userModified: Boolean = false): String? =
        footerLabel(fromDoseSource(kind, userModified))

    /** Explicit source label when a detail row requires a non-empty value. */
    fun doseDetailSourceLabel(kind: DoseSourceKind, userModified: Boolean = false): String =
        doseSourceLabel(kind, userModified) ?: when (kind) {
            DoseSourceKind.SCHEDULE -> "Scheduled"
            else -> "Manual entry"
        }

    private const val COMPUTED_SUFFIX = "-noop"
    private const val LIVE_DAY_KEY = "goose_mg_live"

    /** The phone's own step counter is silent like the strap: it never becomes a fifth source label. */
    private val PHONE_SENSOR_KEYS = setOf("phone", "pedometer", "device-pedometer", "android-sensor")
}
