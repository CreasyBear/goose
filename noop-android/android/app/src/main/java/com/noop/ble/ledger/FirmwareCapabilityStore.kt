package com.noop.ble.ledger

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.util.TreeMap

/** A capability answer. `unknown` means not assessed; it is never a soft `no`. */
enum class TriState(val wire: String) {
    YES("yes"), NO("no"), UNKNOWN("unknown");

    val decisive: Boolean get() = this != UNKNOWN

    companion object {
        fun fromWire(wire: String?): TriState = values().firstOrNull { it.wire == wire } ?: UNKNOWN
    }
}

/**
 * What one strap has shown on one firmware, as read from one source (#97).
 *
 * Keyed by `(deviceKey, fwSource, firmwareVersion)`. The source is in the key because a hello-decoded
 * version and a DIS firmware string are different readings that need not agree in format, so they are
 * never compared with each other. [evidence] holds one line per decided field naming the link that
 * decided it.
 */
data class FirmwareCapabilityRecord(
    val deviceKey: String,
    val fwSource: String,
    val firmwareVersion: String,
    val redactedDeviceId: String,
    val hardwareFamily: String,
    val firstSeenAtMs: Long,
    val lastSeenAtMs: Long,
    val helloShapeBytes: Int? = null,
    val observedLinkCount: Int = 0,
    val rrUnitVerdict: RrUnitVerdict? = null,
    val liveHrServed: TriState = TriState.UNKNOWN,
    val historyServed: TriState = TriState.UNKNOWN,
    val helloDecoded: TriState = TriState.UNKNOWN,
    val encryptedBond: TriState = TriState.UNKNOWN,
    val clockReadback: TriState = TriState.UNKNOWN,
    /** Always `unknown`: nothing observes certificate events, and no command asks for them. */
    val certificateEventsSeen: TriState = TriState.UNKNOWN,
    val evidence: Map<String, String> = emptyMap(),
)

/** One sighting of a firmware on a link. [endOfLink] counts the link; mid-link sightings do not. */
data class FirmwareCapabilityObservation(
    val deviceKey: String,
    val redactedDeviceId: String,
    val fwSource: String,
    val firmwareVersion: String,
    val hardwareFamily: String,
    val observedAtMs: Long,
    val linkId: String? = null,
    val helloShapeBytes: Int? = null,
    val rrUnitVerdict: RrUnitVerdict? = null,
    val liveHrServed: TriState = TriState.UNKNOWN,
    val historyServed: TriState = TriState.UNKNOWN,
    val helloDecoded: TriState = TriState.UNKNOWN,
    val encryptedBond: TriState = TriState.UNKNOWN,
    val clockReadback: TriState = TriState.UNKNOWN,
    val evidence: Map<String, String> = emptyMap(),
    val endOfLink: Boolean = false,
)

/**
 * [previousFirmwareVersion] is the firmware this strap last reported through the same source, when it
 * differs from the one just seen; null otherwise.
 */
data class FirmwareRecordResult(
    val record: FirmwareCapabilityRecord,
    val previousFirmwareVersion: String?,
) {
    val firmwareChanged: Boolean get() = previousFirmwareVersion != null
}

/** What the link saw of its history request. Inputs to one verdict, not stored. */
data class HistoryAssessment(
    val requested: Boolean = false,
    val replyFrames: Int = 0,
    val requestTimedOut: Boolean = false,
)

/** The evidence rules, in one place, so no caller invents a `no`. */
object FirmwareCapabilityEvidence {
    const val LIVE_HR = "liveHrServed"
    const val HISTORY = "historyServed"
    const val HELLO = "helloDecoded"
    const val BOND = "encryptedBond"
    const val CLOCK = "clockReadback"
    const val LIVE_HR_PACKET = "STD_HR_2A37"

    fun observe(
        record: LinkLedgerRecord,
        history: HistoryAssessment,
        observedAtMs: Long,
        endOfLink: Boolean,
    ): FirmwareCapabilityObservation? {
        val directFw = record.firmwareVersion?.takeIf { it.isNotBlank() }
        val disFallbackFw = record.disFwRev?.takeIf { it.isNotBlank() }
        val fw = directFw ?: disFallbackFw ?: return null
        val effectiveFwSource = when {
            directFw != null && record.fwSource != LinkIdentity.FW_SOURCE_NONE -> record.fwSource
            disFallbackFw != null -> LinkIdentity.FW_SOURCE_DIS
            else -> return null
        }
        val evidence = TreeMap<String, String>()
        fun decide(field: String, state: TriState, line: String): TriState {
            if (state.decisive) evidence[field] = "$line · ${record.linkId}"
            return state
        }

        val liveHrPackets = record.packetTypeCounts[LIVE_HR_PACKET] ?: 0
        val liveHr = if (liveHrPackets > 0) {
            decide(LIVE_HR, TriState.YES, "0x2A37 notifications received")
        } else TriState.UNKNOWN

        // `no` is narrow on purpose: asked, the idle window ran out, and not one frame came back, on a link
        // that was plainly alive. A request answered with zero rows is "caught up", which stays unknown.
        val historyVerdict = when {
            record.historyRecords > 0 -> decide(HISTORY, TriState.YES, "${record.historyRecords} history rows banked")
            endOfLink && history.requested && history.requestTimedOut && history.replyFrames == 0 &&
                liveHr == TriState.YES ->
                decide(HISTORY, TriState.NO, "history requested, no reply frames, live HR flowing")
            else -> TriState.UNKNOWN
        }

        val hello = when (record.helloState) {
            LinkIdentity.HELLO_DECODED -> decide(HELLO, TriState.YES, "${record.helloShapeBytes ?: "?"}-byte hello decoded")
            LinkIdentity.HELLO_UNKNOWN_SHAPE ->
                decide(HELLO, TriState.NO, "${record.helloShapeBytes ?: "?"}-byte hello body, shape not decoded")
            else -> TriState.UNKNOWN
        }

        val bond = when {
            record.bondState == "BOND_BONDED_ENCRYPTED" -> decide(BOND, TriState.YES, "OS bond with an encrypted hello")
            record.bondRefusal != null -> decide(BOND, TriState.NO, "bond refused (${record.bondRefusal})")
            else -> TriState.UNKNOWN
        }

        val clock = if (record.clockOffsetMs != null) {
            decide(CLOCK, TriState.YES, "GET_CLOCK answered")
        } else TriState.UNKNOWN

        return FirmwareCapabilityObservation(
            deviceKey = record.deviceKey,
            redactedDeviceId = record.redactedDeviceId,
            fwSource = effectiveFwSource,
            firmwareVersion = fw,
            hardwareFamily = record.hardwareFamily,
            observedAtMs = observedAtMs,
            linkId = record.linkId,
            helloShapeBytes = record.helloShapeBytes,
            rrUnitVerdict = record.rrUnitVerdict,
            liveHrServed = liveHr,
            historyServed = historyVerdict,
            helloDecoded = hello,
            encryptedBond = bond,
            clockReadback = clock,
            evidence = evidence,
            endOfLink = endOfLink,
        )
    }

    /** Last decisive observation wins; `unknown` never overwrites, and takes no evidence line with it. */
    internal fun merge(existing: FirmwareCapabilityRecord?, obs: FirmwareCapabilityObservation, cleanFw: String): FirmwareCapabilityRecord {
        val base = existing ?: FirmwareCapabilityRecord(
            deviceKey = obs.deviceKey,
            fwSource = obs.fwSource,
            firmwareVersion = cleanFw,
            redactedDeviceId = LinkLedgerRedactor.redact(obs.redactedDeviceId.ifBlank { "unknown" }),
            hardwareFamily = LinkLedgerRedactor.redact(obs.hardwareFamily.ifBlank { "unknown" }),
            firstSeenAtMs = obs.observedAtMs,
            lastSeenAtMs = obs.observedAtMs,
        )
        val evidence = TreeMap(base.evidence)
        fun pick(field: String, old: TriState, new: TriState): TriState {
            if (!new.decisive) return old
            val line = obs.evidence[field]
            if (line != null) evidence[field] = LinkLedgerRedactor.redact(line) else evidence.remove(field)
            return new
        }
        // Prefer a decisive R-R verdict (MS_1000 / TICKS_1024) over INCONCLUSIVE/null when merging.
        fun decisiveRr(v: RrUnitVerdict?) = v == RrUnitVerdict.MS_1000 || v == RrUnitVerdict.TICKS_1024
        val rr = when {
            decisiveRr(obs.rrUnitVerdict) -> obs.rrUnitVerdict
            decisiveRr(base.rrUnitVerdict) -> base.rrUnitVerdict
            else -> obs.rrUnitVerdict ?: base.rrUnitVerdict
        }
        return base.copy(
            hardwareFamily = obs.hardwareFamily.takeIf { it.isNotBlank() && it != "unknown" }
                ?.let { LinkLedgerRedactor.redact(it) } ?: base.hardwareFamily,
            firstSeenAtMs = minOf(base.firstSeenAtMs, obs.observedAtMs),
            lastSeenAtMs = maxOf(base.lastSeenAtMs, obs.observedAtMs),
            helloShapeBytes = obs.helloShapeBytes ?: base.helloShapeBytes,
            observedLinkCount = base.observedLinkCount + if (obs.endOfLink) 1 else 0,
            rrUnitVerdict = rr,
            liveHrServed = pick(LIVE_HR, base.liveHrServed, obs.liveHrServed),
            historyServed = pick(HISTORY, base.historyServed, obs.historyServed),
            helloDecoded = pick(HELLO, base.helloDecoded, obs.helloDecoded),
            encryptedBond = pick(BOND, base.encryptedBond, obs.encryptedBond),
            clockReadback = pick(CLOCK, base.clockReadback, obs.clockReadback),
            evidence = evidence,
        )
    }

    /**
     * The firmware [obs] replaces, if any: the newest row from the same source, when it is a different
     * version and not newer than this observation (a late, older sighting is not a change).
     */
    internal fun replacedFirmware(latestSameSource: FirmwareCapabilityRecord?, obs: FirmwareCapabilityObservation, cleanFw: String): String? {
        if (latestSameSource == null) return null
        if (latestSameSource.firmwareVersion == cleanFw) return null
        if (obs.observedAtMs < latestSameSource.lastSeenAtMs) return null
        return latestSameSource.firmwareVersion
    }

    internal fun cleanFirmware(obs: FirmwareCapabilityObservation): String {
        val clean = LinkLedgerRedactor.redact(obs.firmwareVersion.trim())
        require(clean.isNotBlank()) { "firmwareVersion must not be blank" }
        return clean
    }

    internal val ORDER: Comparator<FirmwareCapabilityRecord> =
        compareBy<FirmwareCapabilityRecord> { it.deviceKey }.thenBy { it.firstSeenAtMs }.thenBy { it.fwSource }.thenBy { it.firmwareVersion }
}

/**
 * Capability rows per `(deviceKey, fwSource, firmwareVersion)`, in the link ledger's database (#97).
 *
 * [recordObservation] is one transaction: find the firmware this one replaces (same source only), note
 * it once on the link row, and merge the capability row.
 */
interface FirmwareCapabilityStore {
    fun recordObservation(observation: FirmwareCapabilityObservation): FirmwareRecordResult
    fun find(deviceKey: String, fwSource: String, firmwareVersion: String): FirmwareCapabilityRecord?

    /** Newest row for the device, from [fwSource] when given: the last firmware it reported. */
    fun latestForDevice(deviceKey: String, fwSource: String? = null): FirmwareCapabilityRecord?
    fun allForDevice(deviceKey: String): List<FirmwareCapabilityRecord>
    fun all(): List<FirmwareCapabilityRecord>
    fun exportRedactedJson(): String = FirmwareCapabilityExport.toRedactedJson(all())
}

/** Deterministic redacted JSON for [FirmwareCapabilityRecord]s (#97). The device key is not exported. */
object FirmwareCapabilityExport {
    const val FORMAT_ID = "goose-firmware-capabilities-v2"
    const val SCHEMA_VERSION = 2

    fun toRedactedJson(records: List<FirmwareCapabilityRecord>): String {
        val sorted = records.sortedWith(
            compareBy<FirmwareCapabilityRecord> { it.redactedDeviceId }
                .thenBy { it.firstSeenAtMs }.thenBy { it.fwSource }.thenBy { it.firmwareVersion },
        )
        val sb = StringBuilder(256 + sorted.size * 512)
        sb.append("{\n")
        sb.append("  \"format\": ").append(LinkLedgerExport.jsonString(FORMAT_ID)).append(",\n")
        sb.append("  \"schema_version\": ").append(SCHEMA_VERSION).append(",\n")
        sb.append("  \"record_count\": ").append(sorted.size).append(",\n")
        sb.append("  \"records\": [")
        if (sorted.isNotEmpty()) sb.append('\n')
        sorted.forEachIndexed { idx, r ->
            val fields = listOf(
                "certificate_events_seen" to LinkLedgerExport.jsonString(r.certificateEventsSeen.wire),
                "clock_readback" to LinkLedgerExport.jsonString(r.clockReadback.wire),
                "encrypted_bond" to LinkLedgerExport.jsonString(r.encryptedBond.wire),
                "evidence" to encodeEvidence(r.evidence),
                "firmware_version" to LinkLedgerExport.jsonString(r.firmwareVersion),
                "first_seen_at_ms" to r.firstSeenAtMs.toString(),
                "fw_source" to LinkLedgerExport.jsonString(r.fwSource),
                "hardware_family" to LinkLedgerExport.jsonString(r.hardwareFamily),
                "hello_decoded" to LinkLedgerExport.jsonString(r.helloDecoded.wire),
                "hello_shape_bytes" to (r.helloShapeBytes?.toString() ?: "null"),
                "history_served" to LinkLedgerExport.jsonString(r.historyServed.wire),
                "last_seen_at_ms" to r.lastSeenAtMs.toString(),
                "live_hr_served" to LinkLedgerExport.jsonString(r.liveHrServed.wire),
                "observed_link_count" to r.observedLinkCount.toString(),
                "redacted_device_id" to LinkLedgerExport.jsonString(r.redactedDeviceId),
                "rr_unit_verdict" to (r.rrUnitVerdict?.let { LinkLedgerExport.jsonString(it.wireTag) } ?: "null"),
            )
            sb.append("    {\n")
            fields.forEachIndexed { i, (k, v) ->
                sb.append("      \"").append(k).append("\": ").append(v).append(if (i + 1 < fields.size) ",\n" else "\n")
            }
            sb.append("    }")
            if (idx + 1 < sorted.size) sb.append(',')
            sb.append('\n')
        }
        sb.append(if (sorted.isNotEmpty()) "  ]\n" else "]\n")
        sb.append("}\n")
        val out = sb.toString()
        val leaks = LinkLedgerRedactor.findPiiLeaks(out)
        if (leaks.isNotEmpty()) {
            throw IllegalStateException("Firmware capability export aborted: unredacted identifier (${leaks.joinToString(",")})")
        }
        return out
    }

    internal fun encodeEvidence(evidence: Map<String, String>): String =
        TreeMap(evidence).entries.joinToString(",", "{", "}") { (k, v) ->
            LinkLedgerExport.jsonString(k) + ":" + LinkLedgerExport.jsonString(v)
        }

    internal fun decodeEvidence(json: String?): Map<String, String> {
        if (json.isNullOrBlank()) return emptyMap()
        val obj = JSONObject(json)
        val out = TreeMap<String, String>()
        for (k in obj.keys()) out[k] = obj.getString(k)
        return out
    }
}

/** SQLite [FirmwareCapabilityStore] in the link ledger's own database and under its lock. */
class SqliteFirmwareCapabilityStore(private val ledger: SqliteLinkLedger) : FirmwareCapabilityStore {

    private val lock get() = ledger.db.lock

    override fun recordObservation(observation: FirmwareCapabilityObservation): FirmwareRecordResult =
        recordObservation(observation, endedLink = null)

    /** The closed row, selected-source firmware comparison and count commit together. */
    internal fun finishLink(row: LinkLedgerRecord, observation: FirmwareCapabilityObservation?) {
        if (observation == null) ledger.upsert(row) else recordObservation(observation, endedLink = row)
    }

    private fun recordObservation(
        observation: FirmwareCapabilityObservation,
        endedLink: LinkLedgerRecord?,
    ): FirmwareRecordResult {
        val cleanFw = FirmwareCapabilityEvidence.cleanFirmware(observation)
        ledger.flush()
        synchronized(lock) {
            val db = ledger.db.writableDatabase
            db.beginTransaction()
            try {
                if (endedLink != null) ledger.upsertInTransaction(endedLink)
                val previous = FirmwareCapabilityEvidence.replacedFirmware(
                    latestLocked(db, observation.deviceKey, observation.fwSource), observation, cleanFw,
                )
                val merged = FirmwareCapabilityEvidence.merge(
                    findLocked(db, observation.deviceKey, observation.fwSource, cleanFw), observation, cleanFw,
                )
                if (previous != null && observation.linkId != null) {
                    ledger.setFirmwareChangedFromOnce(db, observation.linkId, previous)
                }
                check(db.insertWithOnConflict(TABLE, null, values(merged), SQLiteDatabase.CONFLICT_REPLACE) != -1L)
                db.setTransactionSuccessful()
                return FirmwareRecordResult(merged, previous)
            } finally {
                db.endTransaction()
            }
        }
    }

    override fun find(deviceKey: String, fwSource: String, firmwareVersion: String): FirmwareCapabilityRecord? =
        synchronized(lock) {
            findLocked(ledger.db.readableDatabase, deviceKey, fwSource, LinkLedgerRedactor.redact(firmwareVersion.trim()))
        }

    override fun latestForDevice(deviceKey: String, fwSource: String?): FirmwareCapabilityRecord? =
        synchronized(lock) { latestLocked(ledger.db.readableDatabase, deviceKey, fwSource) }

    override fun allForDevice(deviceKey: String): List<FirmwareCapabilityRecord> = synchronized(lock) {
        ledger.db.readableDatabase.rawQuery("$SELECT WHERE deviceKey = ?", arrayOf(deviceKey))
            .use { read(it) }.sortedWith(FirmwareCapabilityEvidence.ORDER)
    }

    override fun all(): List<FirmwareCapabilityRecord> = synchronized(lock) {
        ledger.db.readableDatabase.rawQuery(SELECT, null).use { read(it) }.sortedWith(FirmwareCapabilityEvidence.ORDER)
    }

    private fun findLocked(db: SQLiteDatabase, deviceKey: String, fwSource: String, firmwareVersion: String) =
        db.rawQuery(
            "$SELECT WHERE deviceKey = ? AND fwSource = ? AND firmwareVersion = ?",
            arrayOf(deviceKey, fwSource, firmwareVersion),
        ).use { read(it).firstOrNull() }

    private fun latestLocked(db: SQLiteDatabase, deviceKey: String, fwSource: String?): FirmwareCapabilityRecord? {
        val bySource = if (fwSource != null) " AND fwSource = ?" else ""
        return db.rawQuery(
            "$SELECT WHERE deviceKey = ?$bySource ORDER BY lastSeenAtMs DESC, firstSeenAtMs DESC, firmwareVersion DESC LIMIT 1",
            listOfNotNull(deviceKey, fwSource).toTypedArray(),
        ).use { read(it).firstOrNull() }
    }

    private fun values(r: FirmwareCapabilityRecord) = ContentValues().apply {
        put("deviceKey", r.deviceKey)
        put("fwSource", r.fwSource)
        put("firmwareVersion", r.firmwareVersion)
        put("redactedDeviceId", r.redactedDeviceId)
        put("hardwareFamily", r.hardwareFamily)
        put("firstSeenAtMs", r.firstSeenAtMs)
        put("lastSeenAtMs", r.lastSeenAtMs)
        put("helloShapeBytes", r.helloShapeBytes)
        put("observedLinkCount", r.observedLinkCount)
        put("rrUnitVerdict", r.rrUnitVerdict?.wireTag)
        put("liveHrServed", r.liveHrServed.wire)
        put("historyServed", r.historyServed.wire)
        put("helloDecoded", r.helloDecoded.wire)
        put("encryptedBond", r.encryptedBond.wire)
        put("clockReadback", r.clockReadback.wire)
        put("certificateEventsSeen", TriState.UNKNOWN.wire)
        put("evidenceJson", FirmwareCapabilityExport.encodeEvidence(r.evidence))
    }

    private fun read(c: Cursor): List<FirmwareCapabilityRecord> {
        val out = ArrayList<FirmwareCapabilityRecord>(c.count)
        while (c.moveToNext()) {
            out.add(
                FirmwareCapabilityRecord(
                    deviceKey = c.getString(0),
                    fwSource = c.getString(1),
                    firmwareVersion = c.getString(2),
                    redactedDeviceId = c.getString(3),
                    hardwareFamily = c.getString(4),
                    firstSeenAtMs = c.getLong(5),
                    lastSeenAtMs = c.getLong(6),
                    helloShapeBytes = if (c.isNull(7)) null else c.getInt(7),
                    observedLinkCount = c.getInt(8),
                    rrUnitVerdict = if (c.isNull(9)) null else RrUnitVerdict.fromWireTag(c.getString(9)),
                    liveHrServed = TriState.fromWire(c.getString(10)),
                    historyServed = TriState.fromWire(c.getString(11)),
                    helloDecoded = TriState.fromWire(c.getString(12)),
                    encryptedBond = TriState.fromWire(c.getString(13)),
                    clockReadback = TriState.fromWire(c.getString(14)),
                    certificateEventsSeen = TriState.fromWire(c.getString(15)),
                    evidence = FirmwareCapabilityExport.decodeEvidence(c.getString(16)),
                ),
            )
        }
        return out
    }

    internal companion object {
        private const val TABLE = LinkLedgerDb.TABLE_CAPABILITIES
        internal const val SELECT =
            "SELECT deviceKey, fwSource, firmwareVersion, redactedDeviceId, hardwareFamily, firstSeenAtMs, " +
                "lastSeenAtMs, helloShapeBytes, observedLinkCount, rrUnitVerdict, liveHrServed, historyServed, " +
                "helloDecoded, encryptedBond, clockReadback, certificateEventsSeen, evidenceJson FROM $TABLE"
    }
}

/**
 * In-memory [FirmwareCapabilityStore] with the same behaviour as [SqliteFirmwareCapabilityStore]. Give it
 * the [linkLedger] it should note a firmware change on.
 */
class InMemoryFirmwareCapabilityStore(private val linkLedger: LinkLedgerStore? = null) : FirmwareCapabilityStore {
    private val lock = Any()
    private val records = LinkedHashMap<Triple<String, String, String>, FirmwareCapabilityRecord>()

    override fun recordObservation(observation: FirmwareCapabilityObservation): FirmwareRecordResult {
        val cleanFw = FirmwareCapabilityEvidence.cleanFirmware(observation)
        synchronized(lock) {
            val previous = FirmwareCapabilityEvidence.replacedFirmware(
                latestForDevice(observation.deviceKey, observation.fwSource), observation, cleanFw,
            )
            val key = Triple(observation.deviceKey, observation.fwSource, cleanFw)
            val merged = FirmwareCapabilityEvidence.merge(records[key], observation, cleanFw)
            if (previous != null && observation.linkId != null) {
                linkLedger?.setFirmwareChangedFromOnce(observation.linkId, previous)
            }
            records[key] = merged
            return FirmwareRecordResult(merged, previous)
        }
    }

    override fun find(deviceKey: String, fwSource: String, firmwareVersion: String): FirmwareCapabilityRecord? =
        synchronized(lock) { records[Triple(deviceKey, fwSource, LinkLedgerRedactor.redact(firmwareVersion.trim()))] }

    override fun latestForDevice(deviceKey: String, fwSource: String?): FirmwareCapabilityRecord? = synchronized(lock) {
        records.values
            .filter { it.deviceKey == deviceKey && (fwSource == null || it.fwSource == fwSource) }
            .sortedWith(
                compareByDescending<FirmwareCapabilityRecord> { it.lastSeenAtMs }
                    .thenByDescending { it.firstSeenAtMs }.thenByDescending { it.firmwareVersion },
            )
            .firstOrNull()
    }

    override fun allForDevice(deviceKey: String): List<FirmwareCapabilityRecord> = synchronized(lock) {
        records.values.filter { it.deviceKey == deviceKey }.sortedWith(FirmwareCapabilityEvidence.ORDER)
    }

    override fun all(): List<FirmwareCapabilityRecord> = synchronized(lock) {
        records.values.sortedWith(FirmwareCapabilityEvidence.ORDER)
    }
}
