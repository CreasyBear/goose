package com.noop.ble.ledger

/**
 * Explicit timestamp provenance discriminator for biometric observations (issues #92-#94).
 *
 * Separating strap-clock history records, live phone-receipt observations, and imported WHOOP
 * CSV exports prevents mixing incomparable clock domains in downstream analysis or deduplication.
 */
enum class TsSource(val wireTag: String) {
    /** Decoded from strap flash history offload (anchored to strap RTC + clock ref). */
    STRAP_HISTORY("strap_history"),

    /** Received live over BLE (0x2A37 or REALTIME_DATA) and stamped with phone receipt ms. */
    PHONE_LIVE_RX("phone_live_rx"),

    /** Imported from a user-supplied WHOOP CSV/ZIP export archive. */
    WHOOP_CSV_IMPORT("whoop_csv_import"),
    ;

    companion object {
        fun fromWireTag(tag: String?): TsSource? {
            if (tag.isNullOrBlank()) return null
            val normalized = tag.trim().lowercase()
            return entries.firstOrNull { it.wireTag == normalized || it.name.equals(normalized, ignoreCase = true) }
        }
    }
}

/** Explicit reason codes for [TimestampProvenance.validate]. */
enum class ProvenanceReason(val code: String) {
    VALID("valid"),
    MISSING_PHONE_RX_MS("missing_phone_rx_ms"),
    MISSING_STRAP_TS_FOR_HISTORY("missing_strap_ts_for_history"),
    NO_BIOMETRIC_PAYLOAD("no_biometric_payload"),
    INVALID_HR_RANGE("invalid_hr_range"),
    INVALID_RR_VALUE("invalid_rr_value"),
}

/** Result of validating a [LiveBiometricObservation]. */
data class ProvenanceValidation(
    val valid: Boolean,
    val reason: ProvenanceReason,
    val detail: String,
)

/**
 * One HR/R-R observation carrying explicit [tsSource] and millisecond phone receipt timestamp
 * [phoneRxAtMs] (issues #92-#94).
 *
 * [strapTimestampSec] is kept separate from [phoneRxAtMs] so a strap-reported RTC value is never
 * silently substituted for or conflated with phone receipt wall-clock time.
 */
data class LiveBiometricObservation(
    val hrBpm: Int?,
    val rrIntervalsMs: List<Int>,
    val rrRawTicks: List<Int>,
    val tsSource: TsSource,
    val phoneRxAtMs: Long,
    val strapTimestampSec: Long? = null,
    val channel: String = TimestampProvenance.CHANNEL_STD_HR_2A37,
) {
    /** Floor epoch seconds derived from the millisecond phone receipt timestamp. */
    val derivedEpochSec: Long
        get() = phoneRxAtMs / 1000L

    /** Sub-second millisecond offset within [derivedEpochSec] (`0..999`). */
    val phoneRxSubsecMs: Int
        get() = (phoneRxAtMs % 1000L).toInt()
}

/**
 * Helpers for constructing and validating provenance-tagged HR/R-R observations (#92-#94).
 */
object TimestampProvenance {
    const val CHANNEL_STD_HR_2A37 = "0x2A37"
    const val CHANNEL_REALTIME_DATA = "REALTIME_DATA"
    const val CHANNEL_HISTORY_OFFLOAD = "HISTORICAL_DATA"
    const val CHANNEL_WHOOP_CSV = "WHOOP_CSV"

    const val MIN_PLAUSIBLE_HR_BPM = 30
    const val MAX_PLAUSIBLE_HR_BPM = 220
    const val MIN_PLAUSIBLE_RR_MS = 200
    const val MAX_PLAUSIBLE_RR_MS = 3000

    /**
     * Tag one live standard BLE Heart Rate Measurement (0x2A37) notification with
     * [TsSource.PHONE_LIVE_RX] and exact millisecond phone receipt time [phoneRxAtMs].
     */
    fun tagLiveStandardHr(
        hrBpm: Int?,
        rrIntervalsMs: List<Int>,
        rrRawTicks: List<Int>,
        phoneRxAtMs: Long,
    ): LiveBiometricObservation {
        require(phoneRxAtMs > 0L) { "phoneRxAtMs must be positive epoch milliseconds, got $phoneRxAtMs" }
        val plausibleHr = hrBpm?.takeIf { it in MIN_PLAUSIBLE_HR_BPM..MAX_PLAUSIBLE_HR_BPM }
        return LiveBiometricObservation(
            hrBpm = plausibleHr,
            rrIntervalsMs = rrIntervalsMs.toList(),
            rrRawTicks = rrRawTicks.toList(),
            tsSource = TsSource.PHONE_LIVE_RX,
            phoneRxAtMs = phoneRxAtMs,
            strapTimestampSec = null,
            channel = CHANNEL_STD_HR_2A37,
        )
    }

    /**
     * Tag one live proprietary `REALTIME_DATA` frame with [TsSource.PHONE_LIVE_RX] and exact
     * millisecond phone receipt time [phoneRxAtMs], retaining [strapTimestampSec] separately.
     */
    fun tagLiveRealtimeFrame(
        hrBpm: Int?,
        rrIntervalsMs: List<Int>,
        strapTimestampSec: Long?,
        phoneRxAtMs: Long,
    ): LiveBiometricObservation {
        require(phoneRxAtMs > 0L) { "phoneRxAtMs must be positive epoch milliseconds, got $phoneRxAtMs" }
        val plausibleHr = hrBpm?.takeIf { it in MIN_PLAUSIBLE_HR_BPM..MAX_PLAUSIBLE_HR_BPM }
        return LiveBiometricObservation(
            hrBpm = plausibleHr,
            rrIntervalsMs = rrIntervalsMs.toList(),
            rrRawTicks = rrIntervalsMs.toList(),
            tsSource = TsSource.PHONE_LIVE_RX,
            phoneRxAtMs = phoneRxAtMs,
            strapTimestampSec = strapTimestampSec,
            channel = CHANNEL_REALTIME_DATA,
        )
    }

    /**
     * Tag a strap flash historical record with [TsSource.STRAP_HISTORY].
     */
    fun tagStrapHistory(
        hrBpm: Int?,
        rrIntervalsMs: List<Int>,
        strapTimestampSec: Long,
        phoneRxAtMs: Long,
    ): LiveBiometricObservation {
        require(phoneRxAtMs > 0L) { "phoneRxAtMs must be positive epoch milliseconds, got $phoneRxAtMs" }
        return LiveBiometricObservation(
            hrBpm = hrBpm,
            rrIntervalsMs = rrIntervalsMs.toList(),
            rrRawTicks = rrIntervalsMs.toList(),
            tsSource = TsSource.STRAP_HISTORY,
            phoneRxAtMs = phoneRxAtMs,
            strapTimestampSec = strapTimestampSec,
            channel = CHANNEL_HISTORY_OFFLOAD,
        )
    }

    /**
     * Tag a WHOOP CSV archive import record with [TsSource.WHOOP_CSV_IMPORT].
     */
    fun tagWhoopCsvImport(
        hrBpm: Int?,
        rrIntervalsMs: List<Int>,
        recordTimestampSec: Long,
        importedAtMs: Long,
    ): LiveBiometricObservation {
        require(importedAtMs > 0L) { "importedAtMs must be positive epoch milliseconds, got $importedAtMs" }
        return LiveBiometricObservation(
            hrBpm = hrBpm,
            rrIntervalsMs = rrIntervalsMs.toList(),
            rrRawTicks = rrIntervalsMs.toList(),
            tsSource = TsSource.WHOOP_CSV_IMPORT,
            phoneRxAtMs = importedAtMs,
            strapTimestampSec = recordTimestampSec,
            channel = CHANNEL_WHOOP_CSV,
        )
    }

    /**
     * Verify provenance invariants on [observation] and return an explicit reason code.
     */
    fun validate(observation: LiveBiometricObservation): ProvenanceValidation {
        if (observation.phoneRxAtMs <= 0L) {
            return ProvenanceValidation(
                valid = false,
                reason = ProvenanceReason.MISSING_PHONE_RX_MS,
                detail = "phoneRxAtMs must be > 0 (got ${observation.phoneRxAtMs})",
            )
        }
        if (observation.tsSource == TsSource.STRAP_HISTORY &&
            (observation.strapTimestampSec == null || observation.strapTimestampSec <= 0L)
        ) {
            return ProvenanceValidation(
                valid = false,
                reason = ProvenanceReason.MISSING_STRAP_TS_FOR_HISTORY,
                detail = "STRAP_HISTORY requires positive strapTimestampSec",
            )
        }
        if (observation.hrBpm == null && observation.rrIntervalsMs.isEmpty()) {
            return ProvenanceValidation(
                valid = false,
                reason = ProvenanceReason.NO_BIOMETRIC_PAYLOAD,
                detail = "observation carries neither HR nor R-R intervals",
            )
        }
        if (observation.hrBpm != null && observation.hrBpm !in MIN_PLAUSIBLE_HR_BPM..MAX_PLAUSIBLE_HR_BPM) {
            return ProvenanceValidation(
                valid = false,
                reason = ProvenanceReason.INVALID_HR_RANGE,
                detail = "hrBpm=${observation.hrBpm} outside $MIN_PLAUSIBLE_HR_BPM..$MAX_PLAUSIBLE_HR_BPM",
            )
        }
        val badRr = observation.rrIntervalsMs.firstOrNull { it !in MIN_PLAUSIBLE_RR_MS..MAX_PLAUSIBLE_RR_MS }
        if (badRr != null) {
            return ProvenanceValidation(
                valid = false,
                reason = ProvenanceReason.INVALID_RR_VALUE,
                detail = "rrMs=$badRr outside $MIN_PLAUSIBLE_RR_MS..$MAX_PLAUSIBLE_RR_MS",
            )
        }
        return ProvenanceValidation(
            valid = true,
            reason = ProvenanceReason.VALID,
            detail = "source=${observation.tsSource.wireTag} rxMs=${observation.phoneRxAtMs}",
        )
    }
}

/**
 * Bounded, thread-safe ring buffer of recent [LiveBiometricObservation]s for diagnostics and tests.
 */
class LiveProvenanceRing(private val capacity: Int = 256) {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val lock = Any()
    private val buffer = ArrayDeque<LiveBiometricObservation>(capacity)

    fun record(observation: LiveBiometricObservation) {
        synchronized(lock) {
            if (buffer.size >= capacity) buffer.removeFirst()
            buffer.addLast(observation)
        }
    }

    fun latest(): LiveBiometricObservation? = synchronized(lock) { buffer.lastOrNull() }

    fun snapshot(): List<LiveBiometricObservation> = synchronized(lock) { buffer.toList() }

    fun countBySource(): Map<TsSource, Int> = synchronized(lock) {
        val counts = LinkedHashMap<TsSource, Int>()
        for (obs in buffer) {
            counts[obs.tsSource] = (counts[obs.tsSource] ?: 0) + 1
        }
        counts
    }

    fun clear() = synchronized(lock) { buffer.clear() }
}
