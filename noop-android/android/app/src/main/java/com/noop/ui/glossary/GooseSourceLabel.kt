package com.noop.ui.glossary

import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeProvenanceState
import com.noop.analytics.FusionSource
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

    /** Suffix for an inline value or chart call-out. Only a modelled value carries one. */
    fun inlineSuffix(kind: GooseDataSourceKind): String? =
        if (kind == GooseDataSourceKind.MODEL_ESTIMATE) "est." else null

    /** Top-bar / Strap Hub recency, the one place sync state is printed: "Synced 2m ago · 84%". */
    fun formatSyncRecency(lastSyncEpochSec: Long?, nowEpochSec: Long, batteryPct: Int?): String {
        val synced = if (lastSyncEpochSec == null || lastSyncEpochSec <= 0L) {
            "Not synced yet"
        } else {
            val delta = (nowEpochSec - lastSyncEpochSec).coerceAtLeast(0L)
            when {
                delta < 60L -> "Synced just now"
                delta < 3600L -> "Synced ${delta / 60L}m ago"
                delta < 86400L -> "Synced ${delta / 3600L}h ago"
                else -> "Synced ${delta / 86400L}d ago"
            }
        }
        return if (batteryPct == null) synced else "$synced · ${batteryPct.coerceIn(0, 100)}%"
    }

    /**
     * Unified sync or import status: prefers live sync recency when synced, otherwise honest imported
     * or updated timestamp provenance without claiming a live strap sync.
     */
    fun formatSyncOrImportStatus(
        lastSyncEpochSec: Long?,
        nowEpochSec: Long,
        isImported: Boolean = false,
        fallbackTimeLabel: String? = null,
        batteryPct: Int? = null,
    ): String = when {
        lastSyncEpochSec != null && lastSyncEpochSec > 0L ->
            formatSyncRecency(lastSyncEpochSec, nowEpochSec, batteryPct)
        isImported && !fallbackTimeLabel.isNullOrBlank() ->
            "Imported · $fallbackTimeLabel"
        isImported ->
            "Imported"
        !fallbackTimeLabel.isNullOrBlank() ->
            "Updated $fallbackTimeLabel"
        else ->
            formatSyncRecency(null, nowEpochSec, batteryPct)
    }

    /** Top-bar offline badge when disconnected: carries recency or provenance, never bare "OFFLINE". */
    fun formatTopBarOfflineBadge(
        lastSyncEpochSec: Long?,
        nowEpochSec: Long,
        provenanceNote: String? = null,
    ): String {
        if (lastSyncEpochSec != null && lastSyncEpochSec > 0L) {
            val recency = formatSyncRecency(lastSyncEpochSec, nowEpochSec, null).lowercase(Locale.US)
            return "Offline · $recency"
        }
        return if (!provenanceNote.isNullOrBlank()) {
            provenanceNote
        } else {
            "Offline · not synced"
        }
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
