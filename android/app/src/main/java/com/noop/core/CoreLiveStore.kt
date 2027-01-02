package com.noop.core

import com.noop.ProcessWriterAdmission
import com.noop.protocol.DeviceFamily
import com.noop.protocol.StandardHrContact
import com.noop.protocol.toHexLower
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** One reading of a heart rate as the strap sent it (Swift `StandardHRReading`). Nothing is left out of it, and nothing judged. */
data class StrapReading(
    /** When the phone got it. The reading itself says no time. */
    val recvMs: Long,
    val bpm: Int,
    /** The beats in milliseconds, the oldest first. */
    val rr: List<Int>,
    /** What the strap said about skin contact with it. Null when it can say nothing at all. */
    val contact: StandardHrContact?,
) {
    /** Its copy on the disk, which goes once the core has it. */
    internal var kept: LiveWaiting.Segment? = null

    /** When it came, by a clock that nobody can set. For what came before something else in this run of the app. */
    internal val cameNs: Long = System.nanoTime()
}

/**
 * Readings of one strap on one connection, the oldest first. [family] is null for a strap that is no WHOOP. [connected] says
 * that the first of them is the first one of its connection.
 */
class StrapReadings(
    val deviceId: String,
    val family: DeviceFamily?,
    val connected: Boolean,
    readings: List<StrapReading> = emptyList(),
) {
    val readings = ArrayList(readings)
    val beats: Int get() = readings.sumOf { it.rr.size }
}

/**
 * One live frame of the strap as it came. It carries no word about skin, so [contact] is the last one of its connection.
 * [clockBehindSec] is how far the strap's clock was behind the phone's by its own answer on that connection, and null when it
 * had not answered or the two agreed. With that the core gives the reading one time, whenever and with whatever it is asked.
 */
class StrapFrame(val bytes: ByteArray, val receivedAtSec: Int, val contact: StandardHrContact?, val clockBehindSec: Int? = null) {
    /** Its copy on the disk, which goes once the core has it. */
    internal var kept: LiveWaiting.Segment? = null
}

/** What the core found in the readings by its rules, and what of it was new in the store. By kind: `hr`, `rr`, `events`, `battery`. */
data class LiveRows(val read: Map<String, Int>, val new: Map<String, Int>)

/**
 * The one way of a live reading into the store. The phone hands over what came, and the core makes the rows: which number is
 * a heart rate, which is a beat and at which second, and that there is neither without skin contact, are its rules.
 *
 * [CoreRecord.Refused] means that nothing was stored. The caller then still has what it handed over, and asks again. The same
 * readings asked for twice are stored once. Until the core has a reading, a copy of it stands on the disk ([LiveWaiting]).
 */
internal object CoreLiveStore {
    private const val READINGS = "live.storeReadings"
    private const val FRAMES = "live.storeFrames"

    /** Asks [admission] first: while a backup is brought back nothing may be written. */
    suspend fun store(batch: StrapReadings, admission: ProcessWriterAdmission?): LiveRows = write(READINGS, args(batch), admission)

    /** For live frames of a WHOOP, the oldest first. */
    suspend fun storeFrames(deviceId: String, family: DeviceFamily, frames: List<StrapFrame>, admission: ProcessWriterAdmission?): LiveRows =
        write(FRAMES, args(deviceId, family, frames), admission)

    /** Asks for what [keep] wrote down in an earlier process. */
    suspend fun storeLeft(op: String, args: JSONObject, admission: ProcessWriterAdmission?): LiveRows = write(op, args, admission)

    /** Writes [batch] down before anybody waits for the core. */
    fun keep(batch: StrapReadings, on: LiveWaiting) {
        for ((at, reading) in batch.readings.withIndex()) {
            val one = StrapReadings(batch.deviceId, batch.family, connected = batch.connected && at == 0, readings = listOf(reading))
            reading.kept = on.add(READINGS, args(one))
        }
    }

    fun keep(deviceId: String, family: DeviceFamily, frame: StrapFrame, on: LiveWaiting) {
        frame.kept = on.add(FRAMES, args(deviceId, family, listOf(frame)))
    }

    private fun args(batch: StrapReadings) = JSONObject().put("deviceId", batch.deviceId).put("connected", batch.connected)
        .also { args -> batch.family?.let { args.put("family", wire(it)) } }
        .put("readings", JSONArray(batch.readings.map {
            JSONObject().put("recvMs", it.recvMs).put("bpm", it.bpm).put("rr", JSONArray(it.rr))
                .also { reading -> it.contact?.let { said -> reading.put("contact", said.storageValue) } }
        }))

    private fun args(deviceId: String, family: DeviceFamily, frames: List<StrapFrame>) =
        JSONObject().put("deviceId", deviceId).put("family", wire(family))
            .put("frames", JSONArray(frames.map {
                JSONObject().put("hex", it.bytes.toHexLower()).put("receivedAtSec", it.receivedAtSec)
                    .also { frame -> it.contact?.let { said -> frame.put("contact", said.storageValue) } }
                    .also { frame -> it.clockBehindSec?.let { sec -> frame.put("clockBehindSec", sec) } }
            }))

    private fun wire(family: DeviceFamily) = when (family) {
        DeviceFamily.WHOOP4 -> "whoop4"
        DeviceFamily.WHOOP5 -> "whoop5"
    }

    private suspend fun write(op: String, args: JSONObject, admission: ProcessWriterAdmission?): LiveRows {
        val ask: suspend () -> LiveRows = {
            withContext(Dispatchers.IO) {
                val answer = CoreRecord.askNow(op, args) ?: throw CoreRecord.Refused("noAnswer")
                LiveRows(counts(answer, "readRows"), counts(answer, "newRows"))
            }
        }
        if (admission == null) return ask()
        return when (val admitted = admission.admit(ProcessWriterAdmission.Kind.STRAP_READING, block = ask)) {
            is ProcessWriterAdmission.AdmissionResult.Executed -> admitted.value
            else -> throw CoreRecord.Refused(admitted.javaClass.simpleName)
        }
    }

    private fun counts(answer: JSONObject, name: String): Map<String, Int> {
        val rows = answer.optJSONObject(name) ?: throw CoreRecord.Refused("noAnswer", answer)
        return rows.keys().asSequence().associateWith { rows.getInt(it) }
    }
}
