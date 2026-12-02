package com.noop.ble

import com.noop.data.mg.MgWaveIndexStore
import com.noop.mgcore.*
import com.noop.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One owner-initiated enumeration on one bonded MG link. Replies must echo our sequence and verb. */
internal class MgPassiveRecon(private val scope: CoroutineScope, private val index: MgWaveIndexStore,
    private val log: (String) -> Unit, private val link: () -> Pair<String,Int>?, private val lease: CaptureTransferLease,
    private val onTimeoutCancel: (Long) -> Unit,
    private val bleDispatcher: CoroutineDispatcher,
    private val send: (Long,Int,ByteArray,(Int)->Unit)->Boolean) {
    constructor(scope: CoroutineScope, index: MgWaveIndexStore, log: (String) -> Unit,
                link: () -> Pair<String, Int>?, lease: CaptureTransferLease, bleDispatcher: CoroutineDispatcher,
                send: (Int, ByteArray, (Int) -> Unit) -> Boolean) :
        this(scope, index, log, link, lease, {}, bleDispatcher, { _, op, payload, seq -> send(op, payload, seq) })

    constructor(scope: CoroutineScope, index: MgWaveIndexStore, log: (String) -> Unit,
                link: () -> Pair<String, Int>?, bleDispatcher: CoroutineDispatcher,
                send: (Int, ByteArray, (Int) -> Unit) -> Boolean) :
        this(scope, index, log, link, CaptureTransferLease(), bleDispatcher, send)

    companion object {
        private val flags = Whoop5Config.enableR22Sequence.map { it.name }.toSet()
        private val backlogDecimal = Regex("(?:0|[1-9][0-9]{0,2})[.][0-9]")

        private fun publicKey(op: Int, key: String?): String? = key?.takeIf {
            when (op) {
                121 -> it in DeviceConfigWriteGate.ENUMERATED_KEYS
                128 -> it in flags
                else -> false
            }
        }

        fun txDescription(op: Int, payload: ByteArray): String {
            val key = if (payload.size == 1 + DeviceConfigReadProbe.NAME_FIELD_BYTES)
                publicKey(op, DeviceConfigWriteGate.keyNameInSendPayload(payload)) else null
            return "TX opcode=$op key=${key ?: "<unknown>"}"
        }

        private fun receipt(op: Int, key: String, reply: DeviceConfigReadProbe.ValueResponse): String {
            val name = publicKey(op, key)
            val value = when (name) {
                null -> null
                "max_collection_backlog" -> {
                    val start = requireNotNull(reply.echoOffset(key)) + DeviceConfigReadProbe.NAME_FIELD_BYTES
                    val field = reply.record
                    var end = start
                    while (end < field.size && field[end] != 0.toByte() && end - start < 6) end++
                    if (end - start in 3..5 && (end until field.size).all { field[it] == 0.toByte() }) {
                        field.decodeToString(start, end).takeIf(backlogDecimal::matches)
                    } else null
                }
                else -> reply.valueFor(key)?.toChar()?.takeIf { it in '0'..'9' }?.toString()
            }
            return "MG recon opcode=$op key=${name ?: "<unknown>"} status=success value=${value ?: "unavailable"}"
        }
    }

    private data class Pending(val link: Pair<String,Int>, val opcode: Int, val payload: ByteArray,
                               val reply: CompletableDeferred<ByteArray>, var seq: Int? = null)
    private var pending: Pending? = null
    private var series: Job? = null
    private var seriesLink: Pair<String, Int>? = null
    private var ticket: Long? = null
    private val revision = MutableStateFlow(0)
    val changes = revision.asStateFlow()
    private val progress = MutableStateFlow<String?>(null)
    val status = progress.asStateFlow()

    fun allows(op: Int, payload: ByteArray): Boolean =
        op in MgCapabilityLadder.readOpcodes && ticket?.let { allows(it, op, payload) } == true

    /** Queue drain must present the series ticket captured at admission, including for GET_DATA_RANGE. */
    fun allows(queuedTicket: Long, op: Int, payload: ByteArray): Boolean = pending?.let {
        series?.isActive == true && queuedTicket == ticket && lease.permitsRecon(queuedTicket) &&
            it.opcode == op && it.link == link() && it.payload.contentEquals(payload)
    } == true

    fun response(frame: ByteArray) {
        val request = pending ?: return
        if (ticket?.let(lease::permitsRecon) != true || frame.size <= 12 || request.link != link() || (frame[10].toInt() and 255) != request.opcode ||
            (frame[11].toInt() and 255) != request.seq || (frame[12].toInt() and 255) == 2) return
        request.reply.complete(frame.copyOf())
    }

    private suspend fun read(target: Pair<String,Int>, op: Int, payload: ByteArray): ByteArray? {
        val acquired = checkNotNull(ticket)
        if (target != link() || !lease.permitsRecon(acquired)) throw CancellationException("Link changed")
        val p = Pending(target,op,payload,CompletableDeferred())
        pending = p
        return try {
            if (!send(acquired,op,payload) { p.seq = it }) null else withTimeout(3000) { p.reply.await() }
        } finally { pending = null }
    }

    fun start() {
        scope.launch(bleDispatcher) {
            val target = link() ?: return@launch
            if (series != null) return@launch
            val job = coroutineContext.job
            val acquired = lease.beginRecon(target.first) { revoked ->
                try {
                    onTimeoutCancel(revoked)
                } finally {
                    job.cancel()
                }
            } ?: return@launch
            ticket = acquired
            series = job
            seriesLink = target
            var completedSeries = false
            val rows = mutableListOf<ConfigRead>()
            try {
                progress.value = "Reading strap"
                val range = read(target,34,byteArrayOf())?.let { DataRangeReply.parse(it, DeviceFamily.WHOOP5, integrityOk = true, wallNowUnix = System.currentTimeMillis()/1000) }
                if (range is DataRangeReply.Result.Structured && range.ringFault == null) {
                    index.range(target.first,RangeSample(System.currentTimeMillis()/1000,range.writePage,range.capacityPages))
                }
                var expected = 0
                var completed = 0
                var headersKnown = true
                var complete = true
                for ((start,next,get) in listOf(Triple(115,116,121),Triple(117,118,128))) {
                    val keys = linkedSetOf<String>()
                    val header = read(target,start,FeatureFlagProbe.REQUEST_BODY)?.let {
                        FeatureFlagProbe.parseStart(it, DeviceFamily.WHOOP5,start).value
                    }
                    if (header?.resultCode == 1 && header.countIsPlausible) {
                        expected += header.count
                        rows.add(ConfigRead(start,"count",header.count.toString()))
                        var steps = 0
                        while (keys.size < header.count && steps++ < FeatureFlagProbe.MAX_FLAGS) {
                            val bytes = read(target,next,FeatureFlagProbe.REQUEST_BODY) ?: break
                            val item = FeatureFlagProbe.parseNext(bytes, DeviceFamily.WHOOP5,next).value ?: break
                            if (item.resultCode != 1 || item.index == 255) break
                            if (item.validKey && item.key != null && keys.add(item.key)) {
                                rows.add(ConfigRead(next,item.key,item.index.toString()))
                            }
                        }
                        if (keys.size != header.count) complete = false
                    } else { headersKnown = false; complete = false }
                    if (get == 121 && keys.add(DeviceConfigWriteGate.ECG_RAW_DATA_KEY)) expected++
                    for (key in keys) {
                        val bytes = read(target,get,DeviceConfigReadProbe.requestBody(key)) ?: break
                        val reply = DeviceConfigReadProbe.parse(bytes,DeviceFamily.WHOOP5,get).value ?: continue
                        if (reply.isSuccess && reply.echoOffset(key) != null) {
                            log(receipt(get,key,reply))
                            completed++
                            rows.add(ConfigRead(get,key,reply.record.joinToString("") { "%02x".format(it) }))
                        }
                    }
                }
                if (target != link() || !lease.permitsRecon(acquired)) throw CancellationException("Link changed")
                if (complete && completed == expected) index.recordSnapshot(target.first,rows)
                else index.partialRecon(target.first,MgCapabilityLadder.partial(completed,expected.takeIf { headersKnown }))
                progress.value = null
                completedSeries = true
            } catch (e: TimeoutCancellationException) { progress.value = "Strap response timed out" }
            catch (e: CancellationException) { progress.value = null; throw e }
            catch (e: Exception) { progress.value = "Snapshot unavailable" }
            finally {
                ticket = null
                try {
                    lease.endRecon(acquired, revoke = !completedSeries)
                } finally {
                    series = null
                    seriesLink = null
                    revision.value++
                }
            }
        }
    }

    /** Called on the BLE looper when this specific link retires. */
    fun onDisconnected(device: String, generation: Int) {
        if (seriesLink == (device to generation)) series?.cancel()
    }
}
