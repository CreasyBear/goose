package com.noop.core

import com.noop.readmodel.MetricId
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Internal `:core-bridge` JSON wire codecs and fixed JNI selectors for [StorePort] (`DC-COREDB-2085`).
 * Never exported outside `:core-bridge`.
 */
internal object StoreTransfers : StorePort {
    const val WEEK_BASELINES_OP: String = "read.weekBaselines"
    const val DAYS_LEFT_OUT_OP: String = "read.daysLeftOut"

    fun encodeDayRange(from: String, to: String): String =
        JSONObject()
            .put("from", from)
            .put("to", to)
            .toString()

    fun decodeDaysLeftOutOrNull(raw: String?): List<String>? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!text.startsWith("[")) return null
        return try {
            val arr = JSONArray(text)
            val result = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val day = arr.optString(i, "").trim()
                if (day.isEmpty()) return null
                result.add(day)
            }
            result.sorted()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
    }

    fun encodeWeekBaselinesRequest(
        request: WeekBaselinesRequest,
        daysLeftOut: List<String> = emptyList(),
        daysLeftOutUnread: Boolean = false,
    ): String {
        val zoneObj = JSONObject().put("offsetSec", request.zone.offsetSec)
        if (request.zone.transitions.isNotEmpty()) {
            val transitionsArr = JSONArray()
            for (transition in request.zone.transitions.sortedBy { it.epochSec }) {
                transitionsArr.put(
                    JSONObject()
                        .put("epochSec", transition.epochSec)
                        .put("offsetSec", transition.offsetSec),
                )
            }
            zoneObj.put("transitions", transitionsArr)
        }

        val seriesArr = JSONArray()
        for (metricSeries in request.series) {
            val pointsArr = JSONArray()
            for (point in metricSeries.points) {
                if (!point.value.isFinite()) continue
                pointsArr.put(
                    JSONObject()
                        .put("day", point.day.toString())
                        .put("value", point.value),
                )
            }
            seriesArr.put(
                JSONObject()
                    .put("id", metricSeries.id.wireKey)
                    .put("points", pointsArr),
            )
        }

        val leftOutArr = JSONArray()
        for (iso in daysLeftOut.distinct().sorted()) {
            leftOutArr.put(iso)
        }

        return JSONObject()
            .put("shownDay", request.shownDay.toString())
            .put("zone", zoneObj)
            .put("series", seriesArr)
            .put("daysLeftOut", leftOutArr)
            .put("daysLeftOutUnread", daysLeftOutUnread)
            .toString()
    }

    fun decodeWeekBaselinesReply(raw: String): Result<WeekBaselinesReply, CoreStoreError> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") {
            return Result.Err(CoreStoreError.Unavailable)
        }
        return try {
            val root = JSONObject(trimmed)
            extractWireError(root)?.let { err ->
                return Result.Err(err)
            }
            val payload = when {
                root.has("baselines") -> root
                root.optJSONObject("value") != null -> root.getJSONObject("value")
                root.optJSONObject("reply") != null -> root.getJSONObject("reply")
                root.optJSONObject("success") != null -> root.getJSONObject("success")
                else -> return Result.Err(CoreStoreError.Decode)
            }
            extractWireError(payload)?.let { err ->
                return Result.Err(err)
            }

            val shownDayIso = payload.optString("shownDay", "").trim()
            if (shownDayIso.isEmpty()) return Result.Err(CoreStoreError.Decode)
            val shownDay = parseIsoDay(shownDayIso) ?: return Result.Err(CoreStoreError.Decode)

            val weekNeeded = payload.optInt("weekNeeded", -1)
            if (weekNeeded <= 0) return Result.Err(CoreStoreError.Decode)

            val baselinesArr = payload.optJSONArray("baselines") ?: return Result.Err(CoreStoreError.Decode)
            val baselines = ArrayList<MetricBaseline>(baselinesArr.length())
            for (i in 0 until baselinesArr.length()) {
                val item = baselinesArr.optJSONObject(i) ?: return Result.Err(CoreStoreError.Decode)
                val rawId = item.optString("id", "").trim()
                val metricId = MetricId.fromWireOrNull(rawId) ?: return Result.Err(CoreStoreError.Decode)
                val mean = if (item.has("mean") && !item.isNull("mean")) {
                    val v = item.getDouble("mean")
                    if (!v.isFinite()) return Result.Err(CoreStoreError.Decode)
                    v
                } else {
                    null
                }
                val count = item.optInt("count", -1)
                val needed = item.optInt("needed", -1)
                if (count < 0 || needed <= 0) return Result.Err(CoreStoreError.Decode)

                val availability = decodeAvailability(item.optString("availability", ""))
                    ?: return Result.Err(CoreStoreError.Decode)

                val points = ArrayList<BaselinePoint>()
                val pointsArr = item.optJSONArray("points")
                if (pointsArr != null) {
                    for (pIdx in 0 until pointsArr.length()) {
                        val ptObj = pointsArr.optJSONObject(pIdx) ?: return Result.Err(CoreStoreError.Decode)
                        val ptDay = parseIsoDay(ptObj.optString("day", "").trim())
                            ?: return Result.Err(CoreStoreError.Decode)
                        if (!ptObj.has("value") || ptObj.isNull("value")) {
                            return Result.Err(CoreStoreError.Decode)
                        }
                        val ptVal = ptObj.getDouble("value")
                        if (!ptVal.isFinite()) return Result.Err(CoreStoreError.Decode)
                        points.add(BaselinePoint(day = ptDay, value = ptVal))
                    }
                }

                baselines.add(
                    MetricBaseline(
                        id = metricId,
                        mean = if (availability == BaselineAvailability.Ready) mean else null,
                        count = count,
                        needed = needed,
                        availability = availability,
                        points = points,
                    ),
                )
            }

            Result.Ok(
                WeekBaselinesReply(
                    shownDay = shownDay,
                    weekNeeded = weekNeeded,
                    baselines = baselines,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            Result.Err(CoreStoreError.Decode)
        }
    }

    private fun extractWireError(obj: JSONObject): CoreStoreError? {
        if (!obj.has("error") || obj.isNull("error")) return null
        val errObj = obj.optJSONObject("error")
        if (errObj != null) {
            val code = errObj.optString("kind", "").ifBlank {
                errObj.optString("code", "").ifBlank { errObj.optString("error", "") }
            }
            return CoreStoreError.fromWireCode(code)
        }
        return CoreStoreError.fromWireCode(obj.optString("error", ""))
    }

    private fun decodeAvailability(raw: String): BaselineAvailability? =
        when (raw.trim().lowercase(Locale.US)) {
            "ready" -> BaselineAvailability.Ready
            "toofewdays", "too_few_days" -> BaselineAvailability.TooFewDays
            "notloaded", "not_loaded" -> BaselineAvailability.NotLoaded
            else -> null
        }

    private fun parseIsoDay(iso: String): LocalDate? =
        try {
            LocalDate.parse(iso)
        } catch (_: DateTimeParseException) {
            null
        }

    override suspend fun weekBaselines(request: WeekBaselinesRequest) =
        NativeStorePort.weekBaselines(request)

    private fun json(vararg fields: Pair<String, Any?>) = JSONObject().apply {
        for ((key, value) in fields) put(key, value ?: JSONObject.NULL)
    }

    private inline fun <T> List<T>.array(encode: (T) -> Any?) = JSONArray().also { array ->
        for (item in this) array.put(encode(item) ?: JSONObject.NULL)
    }

    // JNI accepts modified UTF-8. Escape each UTF-16 code unit, including both halves of a surrogate pair.
    private fun JSONObject.payload(): String {
        val wire = toString()
        if (wire.all { it.code < 128 }) return wire
        return buildString(wire.length) {
            for (c in wire) {
                if (c.code < 128) append(c)
                else append("\\u").append(c.code.toString(16).padStart(4, '0'))
            }
        }
    }

    private fun integer(value: Any): Long = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> error("Expected integer")
    }

    private fun int(value: Any) = Math.toIntExact(integer(value))
    private fun JSONObject.string(key: String) = get(key) as String
    private fun JSONObject.optionalString(key: String) = if (isNull(key)) null else string(key)
    private fun JSONObject.nullableValue(): Any? = get("value").takeUnless { it === JSONObject.NULL }

    private inline fun <T> JSONObject.list(decode: (Any) -> T): List<T> {
        val items = getJSONArray("value")
        return List(items.length()) { decode(items.get(it)) }
    }

    private fun JSONObject.rowIds(count: Int): List<Long> =
        list(::integer).also { require(it.size == count) }

    private fun JSONObject.device() = PairedDeviceRow(
        id = DeviceId(string("id")), brand = string("brand"), model = string("model"),
        nickname = optionalString("nickname"), peripheralId = optionalString("peripheralId")?.let(::PeripheralId),
        sourceKind = string("sourceKind"), capabilities = string("capabilities"), status = string("status"),
        addedAt = integer(get("addedAt")), lastSeenAt = integer(get("lastSeenAt")),
    )

    private fun JSONObject.receipt() = CommitReceipt(getJSONObject("value").get("changed") as Boolean)

    /** Encode before admission. Never turn a lost write reply into permission to replay. */
    private suspend fun <T> exchange(
        selector: String,
        encode: () -> JSONObject,
        changed: (JSONObject.(T) -> Boolean)? = null,
        decode: JSONObject.() -> T,
    ): Result<T, CoreStoreError> = withContext(Dispatchers.IO) {
        val payload = try {
            encode().payload()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withContext Result.Err(CoreStoreError.Invalid)
        }
        val session = StorePort.ensureOpenBlocking(OpenRequest())
        if (session is Result.Err) return@withContext session
        ensureActive()
        val unanswered = if (changed == null) CoreStoreError.Unavailable else CoreStoreError.UnknownCommit
        val raw = try {
            CoreRuntime.call(selector, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: UnsatisfiedLinkError) {
            return@withContext Result.Err(CoreStoreError.Unavailable)
        } catch (_: IllegalStateException) {
            return@withContext Result.Err(CoreStoreError.Refused)
        } catch (_: Exception) {
            return@withContext Result.Err(if (changed == null) CoreStoreError.Storage else unanswered)
        } ?: return@withContext Result.Err(
            if (CoreRuntime.refusedByStoreLatch(selector)) CoreStoreError.Refused else unanswered,
        )
        val (reply, didChange) = try {
            val input = JSONTokener(raw)
            val root = input.nextValue() as JSONObject
            require(input.nextClean() == '\u0000')
            extractWireError(root)?.let { return@withContext Result.Err(it) }
            val value = root.decode()
            value to (changed?.invoke(root, value) == true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withContext Result.Err(if (changed == null) CoreStoreError.Decode else unanswered)
        }
        if (didChange) StorePort.publish(CommittedChange(changed = true))
        Result.Ok(reply)
    }

    private fun JSONObject.clockFields(
        clock: WriteClock, count: Int, recvMs: List<Long?>?, adjusted: BooleanArray?,
    ) = apply {
        require(adjusted == null || adjusted.size == count)
        require(recvMs == null || (recvMs.size == count && recvMs.all { it == null || it > 0 }))
        require(clock != WriteClock.PHONE_RECEIPT || count == 0 || (recvMs != null && null !in recvMs))
        put("clock", clock.wireTag)
        put("recvMs", recvMs?.array { it } ?: JSONObject.NULL)
        put("clockAdjusted", adjusted?.let { flags ->
            JSONArray().apply { flags.forEach { put(it) } }
        } ?: JSONObject.NULL)
    }

    private fun HrSample.jsonRow() = json(
        "deviceId" to deviceId.value,
        "ts" to ts,
        "bpm" to bpm,
        "synced" to synced,
        "recvMs" to recvMs,
    )

    private fun RrInterval.jsonRow() = json(
        "deviceId" to deviceId.value,
        "ts" to ts,
        "rrMs" to rrMs,
        "seq" to seq,
        "synced" to synced,
        "ord" to ord,
        "srcChannel" to srcChannel,
        "tsSuspect" to tsSuspect,
    )

    private fun EventRow.jsonRow() = json(
        "deviceId" to deviceId.value,
        "ts" to ts,
        "kind" to kind,
        "payloadJSON" to payloadJSON,
        "synced" to synced,
    )

    private fun BatterySample.jsonRow() = json(
        "deviceId" to deviceId.value,
        "ts" to ts,
        "soc" to soc,
        "mv" to mv,
        "synced" to synced,
        "charging" to charging,
        "source" to source,
        "normalizedPct" to normalizedPct,
    )

    private fun Spo2Sample.jsonRow() = json("deviceId" to deviceId.value, "ts" to ts, "red" to red, "ir" to ir, "synced" to synced)

    private fun SkinTempSample.jsonRow() = json(
        "deviceId" to deviceId.value,
        "ts" to ts,
        "raw" to raw,
        "synced" to synced,
        "aux1Raw" to aux1Raw,
        "aux2Raw" to aux2Raw,
    )

    private fun StepSample.jsonRow() = json(
        "deviceId" to deviceId.value,
        "ts" to ts,
        "counter" to counter,
        "activityClass" to activityClass,
        "synced" to synced,
    )

    private fun SleepStateSampleEntity.jsonRow() = json("deviceId" to deviceId.value, "ts" to ts, "state" to state, "rawByte" to rawByte)

    private fun RespSample.jsonRow() = json("deviceId" to deviceId.value, "ts" to ts, "raw" to raw, "synced" to synced)

    private fun GravitySample.jsonRow() = json(
        "deviceId" to deviceId.value,
        "ts" to ts,
        "x" to x,
        "y" to y,
        "z" to z,
        "synced" to synced,
        "dynAccel" to dynAccel,
    )

    private fun PpgHrSample.jsonRow() = json("deviceId" to deviceId.value, "ts" to ts, "bpm" to bpm, "conf" to conf, "synced" to synced)

    private fun PpgWaveformSampleEntity.jsonRow() = json(
        "deviceId" to deviceId.value,
        "ts" to ts,
        "samples" to Base64.getEncoder().encodeToString(samples),
        "burstIndex" to burstIndex,
        "baseCode" to baseCode,
    )

    private fun EcgWaveformSampleEntity.jsonRow() = json(
        "deviceId" to deviceId.value,
        "ts" to ts,
        "sequence" to sequence,
        "record" to Base64.getEncoder().encodeToString(record),
    )

    private fun V18AuxSampleEntity.jsonRow() = json(
        "deviceId" to deviceId.value,
        "ts" to ts,
        "fields" to Base64.getEncoder().encodeToString(fields),
    )

    private fun PairedDeviceRow.jsonRow() = json(
        "id" to id.value,
        "brand" to brand,
        "model" to model,
        "nickname" to nickname,
        "peripheralId" to peripheralId?.value,
        "sourceKind" to sourceKind,
        "capabilities" to capabilities,
        "status" to status,
        "addedAt" to addedAt,
        "lastSeenAt" to lastSeenAt,
    )

    private suspend fun <T> insert(
        selector: String, rows: List<T>, encodeRow: (T) -> JSONObject,
    ): Result<List<Long>, CoreStoreError> = exchange(
        selector,
        encode = { json("rows" to rows.array(encodeRow)) },
        changed = { it.any { id -> id != -1L } },
    ) { rowIds(rows.size) }

    private suspend fun prune(
        selector: String, minTs: EpochSeconds, maxTs: EpochSeconds,
    ): Result<Int, CoreStoreError> = exchange(
        selector,
        encode = { json("minTs" to minTs.value, "maxTs" to maxTs.value) },
        changed = { it > 0 },
    ) { int(get("value")).also { require(it >= 0) } }

    private suspend fun commit(
        selector: String, encode: () -> JSONObject,
    ): Result<CommitReceipt, CoreStoreError> =
        exchange(selector, encode, changed = { it.changed }) { receipt() }

    override suspend fun insertHr(request: InsertHrRequest): Result<InsertHrReply, CoreStoreError> =
        exchange("storePort.insertHr",
            encode = { json("rows" to request.rows.array { it.jsonRow() })
                .clockFields(request.clock, request.rows.size, request.recvMs, request.clockAdjusted) },
            // A duplicate primary row (-1) can still add a new alternate HR observation.
            changed = { get("changed") as Boolean },
        ) {
            InsertHrReply(rowIds(request.rows.size))
        }

    override suspend fun insertRr(request: InsertRrRequest): Result<InsertRrReply, CoreStoreError> =
        exchange("storePort.insertRr",
            encode = { json("rows" to request.rows.array { it.jsonRow() })
                .clockFields(request.clock, request.rows.size, request.recvMs, request.clockAdjusted) },
            changed = { it.value.any { id -> id != -1L } },
        ) {
            InsertRrReply(rowIds(request.rows.size))
        }

    override suspend fun insertEvents(request: InsertEventsRequest): Result<InsertEventsReply, CoreStoreError> =
        insert("storePort.insertEvents", request.rows) { it.jsonRow() }.map(::InsertEventsReply)

    override suspend fun insertBattery(request: InsertBatteryRequest): Result<InsertBatteryReply, CoreStoreError> =
        insert("storePort.insertBattery", request.rows) { it.jsonRow() }.map(::InsertBatteryReply)

    override suspend fun insertSpo2(request: InsertSpo2Request): Result<InsertSpo2Reply, CoreStoreError> =
        insert("storePort.insertSpo2", request.rows) { it.jsonRow() }.map(::InsertSpo2Reply)

    override suspend fun insertSkinTemp(request: InsertSkinTempRequest): Result<InsertSkinTempReply, CoreStoreError> =
        insert("storePort.insertSkinTemp", request.rows) { it.jsonRow() }.map(::InsertSkinTempReply)

    override suspend fun insertSteps(request: InsertStepsRequest): Result<InsertStepsReply, CoreStoreError> =
        insert("storePort.insertSteps", request.rows) { it.jsonRow() }.map(::InsertStepsReply)

    override suspend fun insertSleepState(request: InsertSleepStateRequest): Result<InsertSleepStateReply, CoreStoreError> =
        insert("storePort.insertSleepState", request.rows) { it.jsonRow() }.map(::InsertSleepStateReply)

    override suspend fun upsertLiveSession(request: UpsertLiveSessionRequest): Result<UpsertLiveSessionReply, CoreStoreError> =
        commit("storePort.upsertLiveSession") {
            json(
                "deviceId" to request.deviceId.value,
                "startTs" to request.startTs.value,
                "endTs" to request.endTs,
                "chargeAtStart" to request.chargeAtStart,
                "floorBpm" to request.floorBpm,
                "ceilingBpm" to request.ceilingBpm,
                "inBandSec" to request.inBandSec,
                "belowSec" to request.belowSec,
                "aboveSec" to request.aboveSec,
                "pushCount" to request.pushCount,
                "easeCount" to request.easeCount,
                "hrSource" to request.hrSource,
            )
        }.map(::UpsertLiveSessionReply)

    override suspend fun insertResp(request: InsertRespRequest): Result<InsertRespReply, CoreStoreError> =
        insert("storePort.insertResp", request.rows) { it.jsonRow() }.map(::InsertRespReply)

    override suspend fun insertGravity(request: InsertGravityRequest): Result<InsertGravityReply, CoreStoreError> =
        insert("storePort.insertGravity", request.rows) { it.jsonRow() }.map(::InsertGravityReply)

    override suspend fun insertPpgHr(request: InsertPpgHrRequest): Result<InsertPpgHrReply, CoreStoreError> =
        insert("storePort.insertPpgHr", request.rows) { it.jsonRow() }.map(::InsertPpgHrReply)

    override suspend fun insertPpgWaveform(request: InsertPpgWaveformRequest): Result<InsertPpgWaveformReply, CoreStoreError> =
        insert("storePort.insertPpgWaveform", request.rows) { it.jsonRow() }.map(::InsertPpgWaveformReply)

    override suspend fun insertEcgWaveform(request: InsertEcgWaveformRequest): Result<InsertEcgWaveformReply, CoreStoreError> =
        insert("storePort.insertEcgWaveform", request.rows) { it.jsonRow() }.map(::InsertEcgWaveformReply)

    override suspend fun insertV18Aux(request: InsertV18AuxRequest): Result<InsertV18AuxReply, CoreStoreError> =
        insert("storePort.insertV18Aux", request.rows) { it.jsonRow() }.map(::InsertV18AuxReply)

    override suspend fun prunePpgWaveform(request: PrunePpgWaveformRequest): Result<PrunePpgWaveformReply, CoreStoreError> =
        commit("storePort.prunePpgWaveform") {
            json("deviceId" to request.deviceId.value, "keep" to request.keep)
        }.map(::PrunePpgWaveformReply)

    override suspend fun pruneEcgWaveform(request: PruneEcgWaveformRequest): Result<PruneEcgWaveformReply, CoreStoreError> =
        commit("storePort.pruneEcgWaveform") {
            json("deviceId" to request.deviceId.value, "keep" to request.keep)
        }.map(::PruneEcgWaveformReply)

    override suspend fun pruneV18Aux(request: PruneV18AuxRequest): Result<PruneV18AuxReply, CoreStoreError> =
        commit("storePort.pruneV18Aux") {
            json("deviceId" to request.deviceId.value, "keep" to request.keep)
        }.map(::PruneV18AuxReply)

    override suspend fun promoteWhoop5RrSource(request: PromoteWhoop5RrSourceRequest): Result<PromoteWhoop5RrSourceReply, CoreStoreError> =
        commit("storePort.promoteWhoop5RrSource") {
            json(
                "deviceId" to request.deviceId.value,
                "ts" to request.ts.value,
                "rrMs" to request.rrMs,
                "seq" to request.seq,
                "ord" to request.ord,
                "source" to request.source,
            )
        }.map(::PromoteWhoop5RrSourceReply)

    override suspend fun promoteWhoop4HistoricalRr(request: PromoteWhoop4HistoricalRrRequest): Result<PromoteWhoop4HistoricalRrReply, CoreStoreError> =
        commit("storePort.promoteWhoop4HistoricalRr") {
            json("deviceId" to request.deviceId.value, "ts" to request.ts.value, "rrMs" to request.rrMs, "seq" to request.seq, "ord" to request.ord)
        }.map(::PromoteWhoop4HistoricalRrReply)

    override suspend fun flagWhoop5RrFill(request: FlagWhoop5RrFillRequest): Result<FlagWhoop5RrFillReply, CoreStoreError> =
        commit("storePort.flagWhoop5RrFill") {
            json("deviceId" to request.deviceId.value, "fromTs" to request.fromTs, "toTs" to request.toTs)
        }.map(::FlagWhoop5RrFillReply)

    override suspend fun flagWhoop5RrSentinel(request: FlagWhoop5RrSentinelRequest): Result<FlagWhoop5RrSentinelReply, CoreStoreError> =
        commit("storePort.flagWhoop5RrSentinel") {
            json("deviceId" to request.deviceId.value, "fromTs" to request.fromTs, "toTs" to request.toTs)
        }.map(::FlagWhoop5RrSentinelReply)

    override suspend fun pruneHrByTs(request: PruneHrByTsRequest): Result<PruneHrByTsReply, CoreStoreError> =
        prune("storePort.pruneHrByTs", request.minTs, request.maxTs).map(::PruneHrByTsReply)

    override suspend fun pruneHrAltByTs(request: PruneHrAltByTsRequest): Result<PruneHrAltByTsReply, CoreStoreError> =
        prune("storePort.pruneHrAltByTs", request.minTs, request.maxTs).map(::PruneHrAltByTsReply)

    override suspend fun prunePpgHrByTs(request: PrunePpgHrByTsRequest): Result<PrunePpgHrByTsReply, CoreStoreError> =
        prune("storePort.prunePpgHrByTs", request.minTs, request.maxTs).map(::PrunePpgHrByTsReply)

    override suspend fun pruneRrByTs(request: PruneRrByTsRequest): Result<PruneRrByTsReply, CoreStoreError> =
        prune("storePort.pruneRrByTs", request.minTs, request.maxTs).map(::PruneRrByTsReply)

    override suspend fun pruneSkinTempByTs(request: PruneSkinTempByTsRequest): Result<PruneSkinTempByTsReply, CoreStoreError> =
        prune("storePort.pruneSkinTempByTs", request.minTs, request.maxTs).map(::PruneSkinTempByTsReply)

    override suspend fun pruneStepByTs(request: PruneStepByTsRequest): Result<PruneStepByTsReply, CoreStoreError> =
        prune("storePort.pruneStepByTs", request.minTs, request.maxTs).map(::PruneStepByTsReply)

    override suspend fun pruneRespByTs(request: PruneRespByTsRequest): Result<PruneRespByTsReply, CoreStoreError> =
        prune("storePort.pruneRespByTs", request.minTs, request.maxTs).map(::PruneRespByTsReply)

    override suspend fun pruneGravityByTs(request: PruneGravityByTsRequest): Result<PruneGravityByTsReply, CoreStoreError> =
        prune("storePort.pruneGravityByTs", request.minTs, request.maxTs).map(::PruneGravityByTsReply)

    override suspend fun pruneSpo2ByTs(request: PruneSpo2ByTsRequest): Result<PruneSpo2ByTsReply, CoreStoreError> =
        prune("storePort.pruneSpo2ByTs", request.minTs, request.maxTs).map(::PruneSpo2ByTsReply)

    override suspend fun pruneSleepStateByTs(request: PruneSleepStateByTsRequest): Result<PruneSleepStateByTsReply, CoreStoreError> =
        prune("storePort.pruneSleepStateByTs", request.minTs, request.maxTs).map(::PruneSleepStateByTsReply)

    override suspend fun prunePpgWaveformByTs(request: PrunePpgWaveformByTsRequest): Result<PrunePpgWaveformByTsReply, CoreStoreError> =
        prune("storePort.prunePpgWaveformByTs", request.minTs, request.maxTs).map(::PrunePpgWaveformByTsReply)

    override suspend fun pruneEcgWaveformByTs(request: PruneEcgWaveformByTsRequest): Result<PruneEcgWaveformByTsReply, CoreStoreError> =
        prune("storePort.pruneEcgWaveformByTs", request.minTs, request.maxTs).map(::PruneEcgWaveformByTsReply)

    override suspend fun pruneV18AuxByTs(request: PruneV18AuxByTsRequest): Result<PruneV18AuxByTsReply, CoreStoreError> =
        prune("storePort.pruneV18AuxByTs", request.minTs, request.maxTs).map(::PruneV18AuxByTsReply)

    override suspend fun pruneEventByTs(request: PruneEventByTsRequest): Result<PruneEventByTsReply, CoreStoreError> =
        prune("storePort.pruneEventByTs", request.minTs, request.maxTs).map(::PruneEventByTsReply)

    override suspend fun pruneBatteryByTs(request: PruneBatteryByTsRequest): Result<PruneBatteryByTsReply, CoreStoreError> =
        prune("storePort.pruneBatteryByTs", request.minTs, request.maxTs).map(::PruneBatteryByTsReply)

    override suspend fun pruneDailyMetricByDay(request: PruneDailyMetricByDayRequest): Result<PruneDailyMetricByDayReply, CoreStoreError> =
        exchange("storePort.pruneDailyMetricByDay",
            encode = { json("today" to request.today.value.toString(), "minDay" to request.minDay.value.toString()) },
            changed = { it.value > 0 },
        ) {
            PruneDailyMetricByDayReply(int(get("value")).also { require(it >= 0) })
        }

    override suspend fun pruneSleepSessionByTs(request: PruneSleepSessionByTsRequest): Result<PruneSleepSessionByTsReply, CoreStoreError> =
        prune("storePort.pruneSleepSessionByTs", request.minTs, request.maxTs).map(::PruneSleepSessionByTsReply)

    override suspend fun pairedDevices(request: PairedDevicesRequest): Result<PairedDevicesReply, CoreStoreError> =
        exchange("storePort.pairedDevices",
            encode = { JSONObject() },
        ) {
            PairedDevicesReply(list { (it as JSONObject).device() })
        }

    override suspend fun activeDeviceId(request: ActiveDeviceIdRequest): Result<ActiveDeviceIdReply, CoreStoreError> =
        exchange("storePort.activeDeviceId",
            encode = { JSONObject() },
        ) {
            ActiveDeviceIdReply(nullableValue()?.let { DeviceId(it as String) })
        }

    override suspend fun upsertPairedDevice(request: UpsertPairedDeviceRequest): Result<UpsertPairedDeviceReply, CoreStoreError> =
        commit("storePort.upsertPairedDevice") {
            json("row" to request.row.jsonRow())
        }.map(::UpsertPairedDeviceReply)

    override suspend fun setActive(request: SetActiveRequest): Result<SetActiveReply, CoreStoreError> =
        commit("storePort.setActive") {
            json("id" to request.id.value, "now" to request.now.value)
        }.map(::SetActiveReply)

    override suspend fun touchLastSeen(request: TouchLastSeenRequest): Result<TouchLastSeenReply, CoreStoreError> =
        commit("storePort.touchLastSeen") {
            json("id" to request.id.value, "now" to request.now.value)
        }.map(::TouchLastSeenReply)

    override suspend fun archiveDevice(request: ArchiveDeviceRequest): Result<ArchiveDeviceReply, CoreStoreError> =
        commit("storePort.archiveDevice") {
            json("id" to request.id.value)
        }.map(::ArchiveDeviceReply)

    override suspend fun renameDevice(request: RenameDeviceRequest): Result<RenameDeviceReply, CoreStoreError> =
        commit("storePort.renameDevice") {
            json("id" to request.id.value, "nickname" to request.nickname)
        }.map(::RenameDeviceReply)

    override suspend fun setModel(request: SetModelRequest): Result<SetModelReply, CoreStoreError> =
        commit("storePort.setModel") {
            json("id" to request.id.value, "model" to request.model)
        }.map(::SetModelReply)

    override suspend fun setPeripheralId(request: SetPeripheralIdRequest): Result<SetPeripheralIdReply, CoreStoreError> =
        commit("storePort.setPeripheralId") {
            json("id" to request.id.value, "peripheralId" to request.peripheralId?.value)
        }.map(::SetPeripheralIdReply)

    override suspend fun deviceForPeripheralId(request: DeviceForPeripheralIdRequest): Result<DeviceForPeripheralIdReply, CoreStoreError> =
        exchange("storePort.deviceForPeripheralId",
            encode = { json("peripheralId" to request.peripheralId.value) },
        ) {
            DeviceForPeripheralIdReply((nullableValue() as JSONObject?)?.device())
        }

    override suspend fun clearRecordings(request: ClearRecordingsRequest): Result<ClearRecordingsReply, CoreStoreError> =
        commit("storePort.clearRecordings") {
            json("id" to request.id.value)
        }.map(::ClearRecordingsReply)

    override suspend fun adoptSerial(request: AdoptSerialRequest): Result<AdoptSerialReply, CoreStoreError> =
        exchange("storePort.adoptSerial",
            encode = { json("from" to request.from.value, "to" to request.to.value, "peripheral" to request.peripheral.value) },
            changed = { it.value.adopted },
        ) {
            AdoptSerialReply(AdoptionReceipt(getJSONObject("value").get("adopted") as Boolean))
        }

    override suspend fun pairedDevice(request: PairedDeviceRequest): Result<PairedDeviceReply, CoreStoreError> =
        exchange("storePort.pairedDevice",
            encode = { json("id" to request.id.value) },
        ) {
            PairedDeviceReply((nullableValue() as JSONObject?)?.device())
        }

    override suspend fun bindActivePinIfEmpty(request: BindActivePinIfEmptyRequest): Result<BindActivePinIfEmptyReply, CoreStoreError> =
        exchange("storePort.bindActivePinIfEmpty",
            encode = { json("id" to request.id.value, "pin" to request.pin.value) },
            changed = { it.value.bound },
        ) {
            BindActivePinIfEmptyReply(PinBinding(getJSONObject("value").get("bound") as Boolean))
        }

    override suspend fun earlierIds(request: EarlierIdsRequest): Result<EarlierIdsReply, CoreStoreError> =
        exchange("storePort.earlierIds",
            encode = { json("id" to request.id.value) },
        ) {
            EarlierIdsReply(list { DeviceId(it as String) }.toSet())
        }

    override suspend fun storageFootprint(request: StorageFootprintRequest): Result<StorageFootprintReply, CoreStoreError> =
        exchange("storePort.storageFootprint",
            encode = {
                json(
                    "logicalCounts" to request.logicalCounts.array { json("key" to it.key.name, "count" to it.count) },
                    "sampleRows" to request.sampleRows,
                )
            },
        ) {
            StorageFootprintReply(list { entry ->
                val row = entry as JSONObject
                TableFootprint(StorageTable.valueOf(row.string("key")),
                    if (row.isNull("bytes")) null else integer(row.get("bytes")).also { require(it >= 0) })
            })
        }

    override suspend fun claspBeats(request: ClaspBeatsRequest): Result<ClaspBeatsReply, CoreStoreError> =
        exchange("storePort.claspBeats",
            encode = { json("device" to request.device.value, "from" to request.from.value, "to" to request.to.value) },
        ) {
            ClaspBeatsReply(list { entry ->
                val row = entry as JSONObject
                ClaspBeatRow(integer(row.get("ts")), int(row.get("rrMs")),
                    int(row.get("srcChannel")), row.string("tsSource"))
            })
        }

    override suspend fun claspAnchor(request: ClaspAnchorRequest): Result<ClaspAnchorReply, CoreStoreError> =
        exchange("storePort.claspAnchor",
            encode = { json("reading" to request.reading.value) },
        ) {
            ClaspAnchorReply((nullableValue() as JSONObject?)?.let { row ->
                ClaspAnchor(DeviceId(row.string("deviceId")), integer(row.get("strapSeconds")),
                    integer(row.get("strapSubseconds")))
            })
        }

    override suspend fun promotePinnedDevice(request: PromotePinnedDeviceRequest): Result<PromotionReceipt, CoreStoreError> =
        exchange("storePort.promotePinnedDevice",
            encode = { json("id" to request.id.value, "pin" to request.pin.value, "now" to request.now.value) },
            changed = { it.promoted },
        ) {
            PromotionReceipt(get("promoted") as Boolean, optionalString("activeDeviceId")?.let(::DeviceId))
        }

    private fun number(value: Any) = (value as Number).toDouble().also { require(it.isFinite()) }

    private fun AppleDaily.jsonRow() = json(
        "deviceId" to deviceId.value,
        "day" to day,
        "steps" to steps,
        "activeKcal" to activeKcal,
        "basalKcal" to basalKcal,
        "vo2max" to vo2max,
        "avgHr" to avgHr,
        "maxHr" to maxHr,
        "walkingHr" to walkingHr,
        "weightKg" to weightKg,
    )

    private fun CoachMessageRow.jsonRow() = json(
        "id" to id,
        "role" to role,
        "text" to text,
        "provider" to provider,
        "createdAt" to createdAt,
        "orderIndex" to orderIndex,
    )

    private fun DailyMetric.jsonRow() = json(
        "deviceId" to deviceId.value,
        "day" to day,
        "totalSleepMin" to totalSleepMin,
        "efficiency" to efficiency,
        "deepMin" to deepMin,
        "remMin" to remMin,
        "lightMin" to lightMin,
        "disturbances" to disturbances,
        "restingHr" to restingHr,
        "avgHrv" to avgHrv,
        "recovery" to recovery,
        "strain" to strain,
        "exerciseCount" to exerciseCount,
        "spo2Pct" to spo2Pct,
        "skinTempDevC" to skinTempDevC,
        "respRateBpm" to respRateBpm,
        "steps" to steps,
        "activeKcalEst" to activeKcalEst,
        "spo2Red" to spo2Red,
        "spo2Ir" to spo2Ir,
        "avgSdnn" to avgSdnn,
        "skinTempC" to skinTempC,
        "sleepHrOnly" to sleepHrOnly,
    )

    private fun DayOwnershipRow.jsonRow() = json(
        "day" to day,
        "deviceId" to deviceId.value,
        "locked" to locked,
    )

    private fun DeviceRow.jsonRow() = json(
        "id" to id.value,
        "mac" to mac,
        "name" to name,
        "firstSeen" to firstSeen,
        "lastSeen" to lastSeen,
    )

    private fun LabMarkerRow.jsonRow() = json(
        "id" to id,
        "deviceId" to deviceId.value,
        "markerKey" to markerKey,
        "category" to category,
        "day" to day,
        "takenAt" to takenAt,
        "value" to value,
        "valueText" to valueText,
        "unit" to unit,
        "source" to source,
        "note" to note,
        "referenceText" to referenceText,
    )

    private fun MetricSeriesRow.jsonRow() = json(
        "deviceId" to deviceId.value,
        "day" to day,
        "key" to key,
        "value" to value,
    )

    private fun SleepSession.jsonRow() = json(
        "deviceId" to deviceId.value,
        "startTs" to startTs,
        "endTs" to endTs,
        "efficiency" to efficiency,
        "restingHr" to restingHr,
        "avgHrv" to avgHrv,
        "stagesJSON" to stagesJSON,
        "userEdited" to userEdited,
        "startTsAdjusted" to startTsAdjusted,
        "motionJSON" to motionJSON,
        "sleepStateJSON" to sleepStateJSON,
        "stagingSparse" to stagingSparse,
    )

    private fun WorkoutRow.jsonRow() = json(
        "deviceId" to deviceId.value,
        "startTs" to startTs,
        "endTs" to endTs,
        "sport" to sport,
        "source" to source,
        "durationS" to durationS,
        "energyKcal" to energyKcal,
        "avgHr" to avgHr,
        "maxHr" to maxHr,
        "strain" to strain,
        "distanceM" to distanceM,
        "zonesJSON" to zonesJSON,
        "notes" to notes,
        "routePolyline" to routePolyline,
        "steps" to steps,
    )

    private fun ScoreInputProvenanceRow.jsonRow() = json(
        "deviceId" to deviceId.value,
        "day" to day,
        "key" to key,
        "sourceId" to sourceId,
    )

    private fun NightRef.jsonRow() = json(
        "ownerId" to ownerId,
        "startTs" to startTs,
        "endTs" to endTs,
        "originKind" to originKind,
        "logicalDay" to logicalDay,
        "groupStartTs" to groupStartTs,
        "groupEndTs" to groupEndTs,
    )

    private fun PushWindow.jsonRow() = json(
        "fromDay" to fromDay,
        "toDay" to toDay,
        "startTsInclusive" to startTsInclusive,
        "endTsExclusive" to endTsExclusive,
    )

    private fun PushCapabilities.jsonRow() = json(
        "append" to append,
        "mutable" to mutable,
    )

    private fun JSONObject.appleDaily() = AppleDaily(
        deviceId = DeviceId(string("deviceId")),
        day = string("day"),
        steps = if (isNull("steps")) null else int(get("steps")),
        activeKcal = if (isNull("activeKcal")) null else number(get("activeKcal")),
        basalKcal = if (isNull("basalKcal")) null else number(get("basalKcal")),
        vo2max = if (isNull("vo2max")) null else number(get("vo2max")),
        avgHr = if (isNull("avgHr")) null else int(get("avgHr")),
        maxHr = if (isNull("maxHr")) null else int(get("maxHr")),
        walkingHr = if (isNull("walkingHr")) null else int(get("walkingHr")),
        weightKg = if (isNull("weightKg")) null else number(get("weightKg")),
    )

    private fun JSONObject.batterySample() = BatterySample(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        soc = if (isNull("soc")) null else number(get("soc")),
        mv = if (isNull("mv")) null else int(get("mv")),
        synced = int(get("synced")),
        charging = if (isNull("charging")) null else get("charging") as Boolean,
        source = string("source"),
        normalizedPct = if (isNull("normalizedPct")) null else number(get("normalizedPct")),
    )

    private fun JSONObject.dailyMetric() = DailyMetric(
        deviceId = DeviceId(string("deviceId")),
        day = string("day"),
        totalSleepMin = if (isNull("totalSleepMin")) null else number(get("totalSleepMin")),
        efficiency = if (isNull("efficiency")) null else number(get("efficiency")),
        deepMin = if (isNull("deepMin")) null else number(get("deepMin")),
        remMin = if (isNull("remMin")) null else number(get("remMin")),
        lightMin = if (isNull("lightMin")) null else number(get("lightMin")),
        disturbances = if (isNull("disturbances")) null else int(get("disturbances")),
        restingHr = if (isNull("restingHr")) null else int(get("restingHr")),
        avgHrv = if (isNull("avgHrv")) null else number(get("avgHrv")),
        recovery = if (isNull("recovery")) null else number(get("recovery")),
        strain = if (isNull("strain")) null else number(get("strain")),
        exerciseCount = if (isNull("exerciseCount")) null else int(get("exerciseCount")),
        spo2Pct = if (isNull("spo2Pct")) null else number(get("spo2Pct")),
        skinTempDevC = if (isNull("skinTempDevC")) null else number(get("skinTempDevC")),
        respRateBpm = if (isNull("respRateBpm")) null else number(get("respRateBpm")),
        steps = if (isNull("steps")) null else int(get("steps")),
        activeKcalEst = if (isNull("activeKcalEst")) null else number(get("activeKcalEst")),
        spo2Red = if (isNull("spo2Red")) null else int(get("spo2Red")),
        spo2Ir = if (isNull("spo2Ir")) null else int(get("spo2Ir")),
        avgSdnn = if (isNull("avgSdnn")) null else number(get("avgSdnn")),
        skinTempC = if (isNull("skinTempC")) null else number(get("skinTempC")),
        sleepHrOnly = if (isNull("sleepHrOnly")) null else get("sleepHrOnly") as Boolean,
    )

    private fun JSONObject.dayOwnershipRow() = DayOwnershipRow(
        day = string("day"),
        deviceId = DeviceId(string("deviceId")),
        locked = get("locked") as Boolean,
    )

    private fun JSONObject.deviceRow() = DeviceRow(
        id = DeviceId(string("id")),
        mac = if (isNull("mac")) null else string("mac"),
        name = if (isNull("name")) null else string("name"),
        firstSeen = if (isNull("firstSeen")) null else integer(get("firstSeen")),
        lastSeen = if (isNull("lastSeen")) null else integer(get("lastSeen")),
    )

    private fun JSONObject.dismissedSleep() = DismissedSleep(
        deviceId = DeviceId(string("deviceId")),
        startTs = integer(get("startTs")),
        endTs = integer(get("endTs")),
        managementVisible = get("managementVisible") as Boolean,
    )

    private fun JSONObject.dismissedWorkout() = DismissedWorkout(
        deviceId = DeviceId(string("deviceId")),
        startTs = integer(get("startTs")),
        endTs = integer(get("endTs")),
    )

    private fun JSONObject.gravityWitness() = GravityWitness(
        c = int(get("c")),
        m = integer(get("m")),
    )

    private fun JSONObject.hrTimedRow() = HrTimedRow(
        ts = integer(get("ts")),
        bpm = int(get("bpm")),
        tsSource = string("tsSource"),
        recvMs = if (isNull("recvMs")) null else integer(get("recvMs")),
        alt = get("alt") as Boolean,
    )

    private fun JSONObject.rrTimedRow() = RrTimedRow(
        ts = integer(get("ts")),
        rrMs = int(get("rrMs")),
        tsSource = string("tsSource"),
        recvMs = if (isNull("recvMs")) null else integer(get("recvMs")),
    )

    private fun JSONObject.hrWindowStats() = HrWindowStats(
        n = integer(get("n")),
        avg = if (isNull("avg")) null else number(get("avg")),
        max = if (isNull("max")) null else int(get("max")),
    )

    private fun JSONObject.journalEntry() = JournalEntry(
        deviceId = DeviceId(string("deviceId")),
        day = string("day"),
        question = string("question"),
        answeredYes = get("answeredYes") as Boolean,
        notes = if (isNull("notes")) null else string("notes"),
        numericValue = if (isNull("numericValue")) null else number(get("numericValue")),
    )

    private fun JSONObject.labMarkerRow() = LabMarkerRow(
        id = string("id"),
        deviceId = DeviceId(string("deviceId")),
        markerKey = string("markerKey"),
        category = string("category"),
        day = string("day"),
        takenAt = integer(get("takenAt")),
        value = if (isNull("value")) null else number(get("value")),
        valueText = if (isNull("valueText")) null else string("valueText"),
        unit = string("unit"),
        source = string("source"),
        note = if (isNull("note")) null else string("note"),
        referenceText = if (isNull("referenceText")) null else string("referenceText"),
    )

    private fun JSONObject.liveSessionRow() = LiveSessionRow(
        deviceId = DeviceId(string("deviceId")),
        startTs = integer(get("startTs")),
        endTs = if (isNull("endTs")) null else integer(get("endTs")),
        chargeAtStart = if (isNull("chargeAtStart")) null else number(get("chargeAtStart")),
        floorBpm = number(get("floorBpm")),
        ceilingBpm = number(get("ceilingBpm")),
        inBandSec = number(get("inBandSec")),
        belowSec = number(get("belowSec")),
        aboveSec = number(get("aboveSec")),
        pushCount = int(get("pushCount")),
        easeCount = int(get("easeCount")),
        hrSource = string("hrSource"),
    )

    private fun JSONObject.metricSeriesRow() = MetricSeriesRow(
        deviceId = DeviceId(string("deviceId")),
        day = string("day"),
        key = string("key"),
        value = number(get("value")),
    )

    private fun JSONObject.sleepSession() = SleepSession(
        deviceId = DeviceId(string("deviceId")),
        startTs = integer(get("startTs")),
        endTs = integer(get("endTs")),
        efficiency = if (isNull("efficiency")) null else number(get("efficiency")),
        restingHr = if (isNull("restingHr")) null else int(get("restingHr")),
        avgHrv = if (isNull("avgHrv")) null else number(get("avgHrv")),
        stagesJSON = if (isNull("stagesJSON")) null else string("stagesJSON"),
        userEdited = get("userEdited") as Boolean,
        startTsAdjusted = if (isNull("startTsAdjusted")) null else integer(get("startTsAdjusted")),
        motionJSON = if (isNull("motionJSON")) null else string("motionJSON"),
        sleepStateJSON = if (isNull("sleepStateJSON")) null else string("sleepStateJSON"),
        stagingSparse = if (isNull("stagingSparse")) null else get("stagingSparse") as Boolean,
    )

    private fun JSONObject.workoutRow() = WorkoutRow(
        deviceId = DeviceId(string("deviceId")),
        startTs = integer(get("startTs")),
        endTs = integer(get("endTs")),
        sport = string("sport"),
        source = string("source"),
        durationS = if (isNull("durationS")) null else number(get("durationS")),
        energyKcal = if (isNull("energyKcal")) null else number(get("energyKcal")),
        avgHr = if (isNull("avgHr")) null else int(get("avgHr")),
        maxHr = if (isNull("maxHr")) null else int(get("maxHr")),
        strain = if (isNull("strain")) null else number(get("strain")),
        distanceM = if (isNull("distanceM")) null else number(get("distanceM")),
        zonesJSON = if (isNull("zonesJSON")) null else string("zonesJSON"),
        notes = if (isNull("notes")) null else string("notes"),
        routePolyline = if (isNull("routePolyline")) null else string("routePolyline"),
        steps = if (isNull("steps")) null else int(get("steps")),
    )

    private fun JSONObject.hrBucket() = HrBucket(
        bucket = integer(get("bucket")),
        avgBpm = number(get("avgBpm")),
        minBpm = number(get("minBpm")),
        maxBpm = number(get("maxBpm")),
    )

    private fun JSONObject.streamPresence() = StreamPresence(
        hr = get("hr") as Boolean,
        rr = get("rr") as Boolean,
        gravity = get("gravity") as Boolean,
        steps = get("steps") as Boolean,
    )

    private fun JSONObject.deviceSampleCount() = DeviceSampleCount(
        deviceId = DeviceId(string("deviceId")),
        total = int(get("total")),
    )

    private fun JSONObject.eventRow() = EventRow(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        kind = string("kind"),
        payloadJSON = string("payloadJSON"),
        synced = int(get("synced")),
    )

    private fun JSONObject.hrSample() = HrSample(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        bpm = int(get("bpm")),
        synced = int(get("synced")),
        recvMs = if (isNull("recvMs")) null else integer(get("recvMs")),
    )

    private fun JSONObject.rrInterval() = RrInterval(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        rrMs = int(get("rrMs")),
        seq = int(get("seq")),
        synced = int(get("synced")),
        ord = if (isNull("ord")) null else int(get("ord")),
        srcChannel = if (isNull("srcChannel")) null else int(get("srcChannel")),
        tsSuspect = if (isNull("tsSuspect")) null else int(get("tsSuspect")),
    )

    private fun JSONObject.ppgHrSample() = PpgHrSample(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        bpm = int(get("bpm")),
        conf = number(get("conf")),
        synced = int(get("synced")),
    )

    private fun JSONObject.skinTempSample() = SkinTempSample(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        raw = int(get("raw")),
        synced = int(get("synced")),
        aux1Raw = if (isNull("aux1Raw")) null else int(get("aux1Raw")),
        aux2Raw = if (isNull("aux2Raw")) null else int(get("aux2Raw")),
    )

    private fun JSONObject.stepSample() = StepSample(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        counter = int(get("counter")),
        activityClass = if (isNull("activityClass")) null else int(get("activityClass")),
        synced = int(get("synced")),
    )

    private fun JSONObject.respSample() = RespSample(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        raw = int(get("raw")),
        synced = int(get("synced")),
    )

    private fun JSONObject.spo2Sample() = Spo2Sample(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        red = int(get("red")),
        ir = int(get("ir")),
        synced = int(get("synced")),
    )

    private fun JSONObject.sleepStateSampleEntity() = SleepStateSampleEntity(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        state = int(get("state")),
        rawByte = if (isNull("rawByte")) null else int(get("rawByte")),
    )

    private fun JSONObject.v18AuxSampleEntity() = V18AuxSampleEntity(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        fields = Base64.getDecoder().decode(string("fields")),
    )

    private fun JSONObject.gravitySample() = GravitySample(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        x = number(get("x")),
        y = number(get("y")),
        z = number(get("z")),
        synced = int(get("synced")),
        dynAccel = if (isNull("dynAccel")) null else number(get("dynAccel")),
    )

    private fun JSONObject.ppgWaveformSampleEntity() = PpgWaveformSampleEntity(
        deviceId = DeviceId(string("deviceId")),
        ts = integer(get("ts")),
        samples = Base64.getDecoder().decode(string("samples")),
        burstIndex = if (isNull("burstIndex")) null else int(get("burstIndex")),
        baseCode = if (isNull("baseCode")) null else integer(get("baseCode")),
    )

    private fun JSONObject.pushCapabilities() = PushCapabilities(
        append = get("append") as Boolean,
        mutable = get("mutable") as Boolean,
    )

    private fun JSONObject.sleepEpoch() = SleepEpoch(
        start = integer(get("start")),
        end = integer(get("end")),
    )

    private fun JSONObject.pushDeviceSummary() = PushDeviceSummary(
        deviceId = DeviceId(string("deviceId")),
        capabilities = getJSONObject("capabilities").pushCapabilities(),
    )

    private fun JSONObject.appendPayload() = AppendPayload(
        rowId = RowId(integer(get("rowId"))),
        key = string("key"),
        data = string("data"),
    )

    private fun JSONObject.mutablePayload() = MutablePayload(
        key = string("key"),
        data = string("data"),
    )

    private suspend fun mutation(selector: String, encode: () -> JSONObject): Result<CommitReceipt, CoreStoreError> =
        exchange(selector, encode, changed = { it.changed }) {
            if (has("value")) receipt() else CommitReceipt(get("changed") as Boolean)
        }

    override suspend fun analysisFingerprint(request: AnalysisFingerprintRequest): Result<AnalysisFingerprintReply, CoreStoreError> =
        exchange("storePort.analysisFingerprint", encode = { JSONObject() }) {
            AnalysisFingerprintReply(get("value") as String)
        }

    override suspend fun appleDaily(request: AppleDailyRequest): Result<AppleDailyReply, CoreStoreError> =
        exchange("storePort.appleDaily",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value.toString(),
                "to" to request.to.value.toString(),
            ) },
        ) {
            AppleDailyReply(list { (it as JSONObject).appleDaily() })
        }

    override suspend fun appleDailyCount(request: AppleDailyCountRequest): Result<AppleDailyCountReply, CoreStoreError> =
        exchange("storePort.appleDailyCount",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value.toString(),
                "to" to request.to.value.toString(),
            ) },
        ) {
            AppleDailyCountReply(int(get("value")))
        }

    override suspend fun batteryReadings(request: BatteryReadingsRequest): Result<BatteryReadingsReply, CoreStoreError> =
        exchange("storePort.batteryReadings",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            BatteryReadingsReply(list { (it as JSONObject).batterySample() })
        }

    override suspend fun batterySamples(request: BatterySamplesRequest): Result<BatterySamplesReply, CoreStoreError> =
        exchange("storePort.batterySamples",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            BatterySamplesReply(list { (it as JSONObject).batterySample() })
        }

    override suspend fun clearCoachMessages(request: ClearCoachMessagesRequest): Result<ClearCoachMessagesReply, CoreStoreError> =
        mutation("storePort.clearCoachMessages") {
            JSONObject()
        }.map(::ClearCoachMessagesReply)

    override suspend fun commitHealthConnectWakeDay(request: CommitHealthConnectWakeDayRequest): Result<CommitHealthConnectWakeDayReply, CoreStoreError> =
        exchange("storePort.commitHealthConnectWakeDay",
            encode = { json(
                "metric" to request.metric.jsonRow(),
                "sessions" to request.sessions.array { it.jsonRow() },
            ) },
            changed = { it.value },
        ) {
            CommitHealthConnectWakeDayReply(get("value") as Boolean)
        }

    override suspend fun countBattery(request: CountBatteryRequest): Result<CountBatteryReply, CoreStoreError> =
        exchange("storePort.countBattery", encode = { JSONObject() }) {
            CountBatteryReply(int(get("value")))
        }

    override suspend fun countEcgWaveform(request: CountEcgWaveformRequest): Result<CountEcgWaveformReply, CoreStoreError> =
        exchange("storePort.countEcgWaveform", encode = { JSONObject() }) {
            CountEcgWaveformReply(int(get("value")))
        }

    override suspend fun countEvents(request: CountEventsRequest): Result<CountEventsReply, CoreStoreError> =
        exchange("storePort.countEvents", encode = { JSONObject() }) {
            CountEventsReply(int(get("value")))
        }

    override suspend fun countGravity(request: CountGravityRequest): Result<CountGravityReply, CoreStoreError> =
        exchange("storePort.countGravity", encode = { JSONObject() }) {
            CountGravityReply(int(get("value")))
        }

    override suspend fun countHr(request: CountHrRequest): Result<CountHrReply, CoreStoreError> =
        exchange("storePort.countHr", encode = { JSONObject() }) {
            CountHrReply(int(get("value")))
        }

    override suspend fun countHrInWindow(request: CountHrInWindowRequest): Result<CountHrInWindowReply, CoreStoreError> =
        exchange("storePort.countHrInWindow",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
            ) },
        ) {
            CountHrInWindowReply(int(get("value")))
        }

    override suspend fun countPpgHr(request: CountPpgHrRequest): Result<CountPpgHrReply, CoreStoreError> =
        exchange("storePort.countPpgHr", encode = { JSONObject() }) {
            CountPpgHrReply(int(get("value")))
        }

    override suspend fun countPpgWaveform(request: CountPpgWaveformRequest): Result<CountPpgWaveformReply, CoreStoreError> =
        exchange("storePort.countPpgWaveform", encode = { JSONObject() }) {
            CountPpgWaveformReply(int(get("value")))
        }

    override suspend fun countResp(request: CountRespRequest): Result<CountRespReply, CoreStoreError> =
        exchange("storePort.countResp", encode = { JSONObject() }) {
            CountRespReply(int(get("value")))
        }

    override suspend fun countRr(request: CountRrRequest): Result<CountRrReply, CoreStoreError> =
        exchange("storePort.countRr", encode = { JSONObject() }) {
            CountRrReply(int(get("value")))
        }

    override suspend fun countSkinTemp(request: CountSkinTempRequest): Result<CountSkinTempReply, CoreStoreError> =
        exchange("storePort.countSkinTemp", encode = { JSONObject() }) {
            CountSkinTempReply(int(get("value")))
        }

    override suspend fun countSleepState(request: CountSleepStateRequest): Result<CountSleepStateReply, CoreStoreError> =
        exchange("storePort.countSleepState", encode = { JSONObject() }) {
            CountSleepStateReply(int(get("value")))
        }

    override suspend fun countSpo2(request: CountSpo2Request): Result<CountSpo2Reply, CoreStoreError> =
        exchange("storePort.countSpo2", encode = { JSONObject() }) {
            CountSpo2Reply(int(get("value")))
        }

    override suspend fun countSteps(request: CountStepsRequest): Result<CountStepsReply, CoreStoreError> =
        exchange("storePort.countSteps", encode = { JSONObject() }) {
            CountStepsReply(int(get("value")))
        }

    override suspend fun countV18Aux(request: CountV18AuxRequest): Result<CountV18AuxReply, CoreStoreError> =
        exchange("storePort.countV18Aux", encode = { JSONObject() }) {
            CountV18AuxReply(int(get("value")))
        }

    override suspend fun dailyMetricDays(request: DailyMetricDaysRequest): Result<DailyMetricDaysReply, CoreStoreError> =
        exchange("storePort.dailyMetricDays",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "days" to request.days.array { it.value.toString() },
            ) },
        ) {
            DailyMetricDaysReply(list { LogicalDay(LocalDate.parse(it as String)) })
        }

    override suspend fun dailyMetricDeviceIds(request: DailyMetricDeviceIdsRequest): Result<DailyMetricDeviceIdsReply, CoreStoreError> =
        exchange("storePort.dailyMetricDeviceIds", encode = { JSONObject() }) {
            DailyMetricDeviceIdsReply(list { it as String })
        }

    override suspend fun dailyMetricsRange(request: DailyMetricsRangeRequest): Result<DailyMetricsRangeReply, CoreStoreError> =
        exchange("storePort.dailyMetricsRange",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value.toString(),
                "to" to request.to.value.toString(),
            ) },
        ) {
            DailyMetricsRangeReply(list { (it as JSONObject).dailyMetric() })
        }

    override suspend fun dailyMetricsRangeFlow(request: DailyMetricsRangeFlowRequest): Result<DailyMetricsRangeFlowReply, CoreStoreError> =
        exchange("storePort.dailyMetricsRangeFlow",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value.toString(),
                "to" to request.to.value.toString(),
            ) },
        ) {
            DailyMetricsRangeFlowReply(list { (it as JSONObject).dailyMetric() })
        }

    override suspend fun dayOwner(request: DayOwnerRequest): Result<DayOwnerReply, CoreStoreError> =
        exchange("storePort.dayOwner", encode = { json("day" to request.day.value.toString()) }) {
            DayOwnerReply(nullableValue()?.let { (it as JSONObject).dayOwnershipRow() })
        }

    override suspend fun dayStreamFingerprint(request: DayStreamFingerprintRequest): Result<DayStreamFingerprintReply, CoreStoreError> =
        exchange("storePort.dayStreamFingerprint",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
            ) },
        ) {
            DayStreamFingerprintReply(get("value") as String)
        }

    override suspend fun days(request: DaysRequest): Result<DaysReply, CoreStoreError> =
        exchange("storePort.days", encode = { json("deviceId" to request.deviceId.value) }) {
            DaysReply(list { (it as JSONObject).dailyMetric() })
        }

    override suspend fun daysCount(request: DaysCountRequest): Result<DaysCountReply, CoreStoreError> =
        exchange("storePort.daysCount", encode = { json("deviceId" to request.deviceId.value) }) {
            DaysCountReply(int(get("value")))
        }

    override suspend fun daysFlow(request: DaysFlowRequest): Result<DaysFlowReply, CoreStoreError> =
        exchange("storePort.daysFlow", encode = { json("deviceId" to request.deviceId.value) }) {
            DaysFlowReply(list { (it as JSONObject).dailyMetric() })
        }

    override suspend fun deleteDailyMetricsInRange(request: DeleteDailyMetricsInRangeRequest): Result<DeleteDailyMetricsInRangeReply, CoreStoreError> =
        mutation("storePort.deleteDailyMetricsInRange") {
            json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value.toString(),
                "to" to request.to.value.toString(),
            )
        }.map(::DeleteDailyMetricsInRangeReply)

    override suspend fun deleteDismissedSleep(request: DeleteDismissedSleepRequest): Result<DeleteDismissedSleepReply, CoreStoreError> =
        mutation("storePort.deleteDismissedSleep") {
            json("deviceId" to request.deviceId.value, "startTs" to request.startTs.value)
        }.map(::DeleteDismissedSleepReply)

    override suspend fun deleteLabMarkerRaw(request: DeleteLabMarkerRawRequest): Result<DeleteLabMarkerRawReply, CoreStoreError> =
        mutation("storePort.deleteLabMarkerRaw") {
            json("id" to request.id)
        }.map(::DeleteLabMarkerRawReply)

    override suspend fun deleteMetricSeries(request: DeleteMetricSeriesRequest): Result<DeleteMetricSeriesReply, CoreStoreError> =
        mutation("storePort.deleteMetricSeries") {
            json("deviceId" to request.deviceId.value, "key" to request.key.value)
        }.map(::DeleteMetricSeriesReply)

    override suspend fun deleteMetricSeriesKeyInRange(request: DeleteMetricSeriesKeyInRangeRequest): Result<DeleteMetricSeriesKeyInRangeReply, CoreStoreError> =
        mutation("storePort.deleteMetricSeriesKeyInRange") {
            json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value.toString(),
                "to" to request.to.value.toString(),
                "key" to request.key.value,
            )
        }.map(::DeleteMetricSeriesKeyInRangeReply)

    override suspend fun deleteMetricSeriesPoint(request: DeleteMetricSeriesPointRequest): Result<DeleteMetricSeriesPointReply, CoreStoreError> =
        mutation("storePort.deleteMetricSeriesPoint") {
            json(
                "deviceId" to request.deviceId.value,
                "day" to request.day.value.toString(),
                "key" to request.key.value,
            )
        }.map(::DeleteMetricSeriesPointReply)

    override suspend fun deleteScoreInputProvenanceInRange(request: DeleteScoreInputProvenanceInRangeRequest): Result<DeleteScoreInputProvenanceInRangeReply, CoreStoreError> =
        mutation("storePort.deleteScoreInputProvenanceInRange") {
            json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value.toString(),
                "to" to request.to.value.toString(),
            )
        }.map(::DeleteScoreInputProvenanceInRangeReply)

    override suspend fun deleteSleep(request: DeleteSleepRequest): Result<DeleteSleepReply, CoreStoreError> =
        exchange("storePort.deleteSleep",
            encode = {
                require(request.night.valid)
                json("night" to request.night.jsonRow())
            },
            changed = { it.value.isNotEmpty() },
        ) {
            DeleteSleepReply(list { (it as JSONObject).sleepSession() })
        }

    override suspend fun deleteSleepSession(request: DeleteSleepSessionRequest): Result<DeleteSleepSessionReply, CoreStoreError> =
        mutation("storePort.deleteSleepSession") {
            json("deviceId" to request.deviceId.value, "startTs" to request.startTs.value)
        }.map(::DeleteSleepSessionReply)

    override suspend fun deleteWorkoutByKey(request: DeleteWorkoutByKeyRequest): Result<DeleteWorkoutByKeyReply, CoreStoreError> =
        mutation("storePort.deleteWorkoutByKey") {
            json(
                "deviceId" to request.deviceId.value,
                "startTs" to request.startTs.value,
                "sport" to request.sport,
            )
        }.map(::DeleteWorkoutByKeyReply)

    override suspend fun device(request: DeviceRequest): Result<DeviceReply, CoreStoreError> =
        exchange("storePort.device", encode = { json("id" to request.id.value) }) {
            DeviceReply(nullableValue()?.let { (it as JSONObject).deviceRow() })
        }

    override suspend fun dismissedSleeps(request: DismissedSleepsRequest): Result<DismissedSleepsReply, CoreStoreError> =
        exchange("storePort.dismissedSleeps", encode = { json("deviceId" to request.deviceId.value) }) {
            DismissedSleepsReply(list { (it as JSONObject).dismissedSleep() })
        }

    override suspend fun dismissedWorkouts(request: DismissedWorkoutsRequest): Result<DismissedWorkoutsReply, CoreStoreError> =
        exchange("storePort.dismissedWorkouts", encode = { json("deviceId" to request.deviceId.value) }) {
            DismissedWorkoutsReply(list { (it as JSONObject).dismissedWorkout() })
        }

    override suspend fun distinctQuestions(request: DistinctQuestionsRequest): Result<DistinctQuestionsReply, CoreStoreError> =
        exchange("storePort.distinctQuestions", encode = { json("devices" to request.devices.array { it.value }) }) {
            DistinctQuestionsReply(list { JournalQuestion(it as String) })
        }

    override suspend fun editedSleepSessions(request: EditedSleepSessionsRequest): Result<EditedSleepSessionsReply, CoreStoreError> =
        exchange("storePort.editedSleepSessions", encode = { json("deviceId" to request.deviceId.value) }) {
            EditedSleepSessionsReply(list { (it as JSONObject).sleepSession() })
        }

    override suspend fun editedSleepSessionsFlow(request: EditedSleepSessionsFlowRequest): Result<EditedSleepSessionsFlowReply, CoreStoreError> =
        exchange("storePort.editedSleepSessionsFlow", encode = { json("deviceId" to request.deviceId.value) }) {
            EditedSleepSessionsFlowReply(list { (it as JSONObject).sleepSession() })
        }

    override suspend fun events(request: EventsRequest): Result<EventsReply, CoreStoreError> =
        exchange("storePort.events",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            EventsReply(list { (it as JSONObject).eventRow() })
        }

    override suspend fun eventsByKind(request: EventsByKindRequest): Result<EventsByKindReply, CoreStoreError> =
        exchange("storePort.eventsByKind",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "kind" to request.kind,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            EventsByKindReply(list { (it as JSONObject).eventRow() })
        }

    override suspend fun firstRecordedRrTs(request: FirstRecordedRrTsRequest): Result<FirstRecordedRrTsReply, CoreStoreError> =
        exchange("storePort.firstRecordedRrTs", encode = { json("deviceId" to request.deviceId.value) }) {
            FirstRecordedRrTsReply(nullableValue()?.let { integer(it) })
        }

    override suspend fun firstScorableWhoop5RrTs(request: FirstScorableWhoop5RrTsRequest): Result<FirstScorableWhoop5RrTsReply, CoreStoreError> =
        exchange("storePort.firstScorableWhoop5RrTs", encode = { json("deviceId" to request.deviceId.value) }) {
            FirstScorableWhoop5RrTsReply(nullableValue()?.let { integer(it) })
        }

    override suspend fun firstStepTimestamp(request: FirstStepTimestampRequest): Result<FirstStepTimestampReply, CoreStoreError> =
        exchange("storePort.firstStepTimestamp",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "onset" to request.onset.value,
                "endExclusive" to request.endExclusive.value,
            ) },
        ) {
            FirstStepTimestampReply(nullableValue()?.let { integer(it) })
        }

    override suspend fun gravitySamples(request: GravitySamplesRequest): Result<GravitySamplesReply, CoreStoreError> =
        exchange("storePort.gravitySamples",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            GravitySamplesReply(list { (it as JSONObject).gravitySample() })
        }

    override suspend fun gravityWitnessInWindow(request: GravityWitnessInWindowRequest): Result<GravityWitnessInWindowReply, CoreStoreError> =
        exchange("storePort.gravityWitnessInWindow",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
            ) },
        ) {
            GravityWitnessInWindowReply((get("value") as JSONObject).gravityWitness())
        }

    override suspend fun hasFoodLogs(request: HasFoodLogsRequest): Result<HasFoodLogsReply, CoreStoreError> =
        exchange("storePort.hasFoodLogs", encode = { JSONObject() }) {
            HasFoodLogsReply(get("value") as Boolean)
        }

    override suspend fun hasHrInWindow(request: HasHrInWindowRequest): Result<HasHrInWindowReply, CoreStoreError> =
        exchange("storePort.hasHrInWindow",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
            ) },
        ) {
            HasHrInWindowReply(get("value") as Boolean)
        }

    override suspend fun hasStepActivityClasses(request: HasStepActivityClassesRequest): Result<HasStepActivityClassesReply, CoreStoreError> =
        exchange("storePort.hasStepActivityClasses",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "onset" to request.onset.value,
                "endExclusive" to request.endExclusive.value,
            ) },
        ) {
            HasStepActivityClassesReply(get("value") as Boolean)
        }

    override suspend fun hasWhoop4HistoricalRrSource(request: HasWhoop4HistoricalRrSourceRequest): Result<HasWhoop4HistoricalRrSourceReply, CoreStoreError> =
        exchange("storePort.hasWhoop4HistoricalRrSource", encode = { json("deviceId" to request.deviceId.value) }) {
            HasWhoop4HistoricalRrSourceReply(get("value") as Boolean)
        }

    override suspend fun hasWhoop5RrSource(request: HasWhoop5RrSourceRequest): Result<HasWhoop5RrSourceReply, CoreStoreError> =
        exchange("storePort.hasWhoop5RrSource", encode = { json("deviceId" to request.deviceId.value) }) {
            HasWhoop5RrSourceReply(get("value") as Boolean)
        }

    override suspend fun hideDismissedSleepFromManagement(request: HideDismissedSleepFromManagementRequest): Result<HideDismissedSleepFromManagementReply, CoreStoreError> =
        exchange("storePort.hideDismissedSleepFromManagement",
            encode = { json("deviceId" to request.deviceId.value, "startTs" to request.startTs.value) },
            changed = { it.value > 0 },
        ) {
            HideDismissedSleepFromManagementReply(int(get("value")))
        }

    override suspend fun hrBuckets(request: HrBucketsRequest): Result<HrBucketsReply, CoreStoreError> =
        exchange("storePort.hrBuckets",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "bucketSeconds" to request.bucketSeconds,
            ) },
        ) {
            HrBucketsReply(list { (it as JSONObject).hrBucket() })
        }

    override suspend fun hrDifferingSeconds(request: HrDifferingSecondsRequest): Result<HrDifferingSecondsReply, CoreStoreError> =
        exchange("storePort.hrDifferingSeconds",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
            ) },
        ) {
            HrDifferingSecondsReply(int(get("value")))
        }

    override suspend fun hrSamples(request: HrSamplesRequest): Result<HrSamplesReply, CoreStoreError> =
        exchange("storePort.hrSamples",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            HrSamplesReply(list { (it as JSONObject).hrSample() })
        }

    override suspend fun hrTimed(request: HrTimedRequest): Result<HrTimedReply, CoreStoreError> =
        exchange("storePort.hrTimed",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            HrTimedReply(list { (it as JSONObject).hrTimedRow() })
        }

    override suspend fun hrWindowStats(request: HrWindowStatsRequest): Result<HrWindowStatsReply, CoreStoreError> =
        exchange("storePort.hrWindowStats",
            encode = { json(
                "primaryId" to request.primaryId.value,
                "secondaryId" to request.secondaryId.value,
                "from" to request.from.value,
                "to" to request.to.value,
            ) },
        ) {
            HrWindowStatsReply((get("value") as JSONObject).hrWindowStats())
        }

    override suspend fun insertCoachMessagesRaw(request: InsertCoachMessagesRawRequest): Result<InsertCoachMessagesRawReply, CoreStoreError> =
        mutation("storePort.insertCoachMessagesRaw") {
            json("rows" to request.rows.array { it.jsonRow() })
        }.map(::InsertCoachMessagesRawReply)

    override suspend fun insertLabMarkersRaw(request: InsertLabMarkersRawRequest): Result<InsertLabMarkersRawReply, CoreStoreError> =
        mutation("storePort.insertLabMarkersRaw") {
            json("rows" to request.rows.array { it.jsonRow() })
        }.map(::InsertLabMarkersRawReply)

    override suspend fun insertSleepSession(request: InsertSleepSessionRequest): Result<InsertSleepSessionReply, CoreStoreError> =
        exchange("storePort.insertSleepSession",
            encode = { json("row" to request.row.jsonRow()) },
            changed = { it.value != -1L },
        ) {
            InsertSleepSessionReply(integer(get("value")))
        }

    override suspend fun journal(request: JournalRequest): Result<JournalReply, CoreStoreError> =
        exchange("storePort.journal",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value.toString(),
                "to" to request.to.value.toString(),
            ) },
        ) {
            JournalReply(list { (it as JSONObject).journalEntry() })
        }

    override suspend fun labMarkerById(request: LabMarkerByIdRequest): Result<LabMarkerByIdReply, CoreStoreError> =
        exchange("storePort.labMarkerById", encode = { json("id" to request.id) }) {
            LabMarkerByIdReply(nullableValue()?.let { (it as JSONObject).labMarkerRow() })
        }

    override suspend fun labMarkersByCategory(request: LabMarkersByCategoryRequest): Result<LabMarkersByCategoryReply, CoreStoreError> =
        exchange("storePort.labMarkersByCategory", encode = { json("deviceId" to request.deviceId.value, "category" to request.category) }) {
            LabMarkersByCategoryReply(list { (it as JSONObject).labMarkerRow() })
        }

    override suspend fun labMarkersByKey(request: LabMarkersByKeyRequest): Result<LabMarkersByKeyReply, CoreStoreError> =
        exchange("storePort.labMarkersByKey", encode = { json("deviceId" to request.deviceId.value, "markerKey" to request.markerKey) }) {
            LabMarkersByKeyReply(list { (it as JSONObject).labMarkerRow() })
        }

    override suspend fun lastStepTimestamp(request: LastStepTimestampRequest): Result<LastStepTimestampReply, CoreStoreError> =
        exchange("storePort.lastStepTimestamp",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "onset" to request.onset.value,
                "endExclusive" to request.endExclusive.value,
            ) },
        ) {
            LastStepTimestampReply(nullableValue()?.let { integer(it) })
        }

    override suspend fun latestBattery(request: LatestBatteryRequest): Result<LatestBatteryReply, CoreStoreError> =
        exchange("storePort.latestBattery", encode = { json("deviceId" to request.deviceId.value) }) {
            LatestBatteryReply(nullableValue()?.let { (it as JSONObject).batterySample() })
        }

    override suspend fun latestHr(request: LatestHrRequest): Result<LatestHrReply, CoreStoreError> =
        exchange("storePort.latestHr", encode = { json("deviceId" to request.deviceId.value) }) {
            LatestHrReply(nullableValue()?.let { (it as JSONObject).hrSample() })
        }

    override suspend fun latestHrSampleTs(request: LatestHrSampleTsRequest): Result<LatestHrSampleTsReply, CoreStoreError> =
        exchange("storePort.latestHrSampleTs", encode = { json("deviceId" to request.deviceId.value) }) {
            LatestHrSampleTsReply(nullableValue()?.let { integer(it) })
        }

    override suspend fun latestMetricSeriesRow(request: LatestMetricSeriesRowRequest): Result<LatestMetricSeriesRowReply, CoreStoreError> =
        exchange("storePort.latestMetricSeriesRow", encode = { json("deviceId" to request.deviceId.value, "key" to request.key.value) }) {
            LatestMetricSeriesRowReply(nullableValue()?.let { (it as JSONObject).metricSeriesRow() })
        }

    override suspend fun latestNumericForCell(request: LatestNumericForCellRequest): Result<LatestNumericForCellReply, CoreStoreError> =
        exchange("storePort.latestNumericForCell",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "markerKey" to request.markerKey,
                "day" to request.day.value.toString(),
            ) },
        ) {
            LatestNumericForCellReply(nullableValue()?.let { number(it) })
        }

    override suspend fun legacyHydrationInputs(request: LegacyHydrationInputsRequest): Result<LegacyHydrationInputsReply, CoreStoreError> =
        exchange("storePort.legacyHydrationInputs", encode = { JSONObject() }) {
            LegacyHydrationInputsReply(list { (it as JSONObject).metricSeriesRow() })
        }

    override suspend fun legacyJournalInputs(request: LegacyJournalInputsRequest): Result<LegacyJournalInputsReply, CoreStoreError> =
        exchange("storePort.legacyJournalInputs", encode = { JSONObject() }) {
            LegacyJournalInputsReply(list { (it as JSONObject).journalEntry() })
        }

    override suspend fun legacyWhoop5RrWithheld(request: LegacyWhoop5RrWithheldRequest): Result<LegacyWhoop5RrWithheldReply, CoreStoreError> =
        exchange("storePort.legacyWhoop5RrWithheld",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
            ) },
        ) {
            LegacyWhoop5RrWithheldReply(get("value") as Boolean)
        }

    override suspend fun markerKeysPresent(request: MarkerKeysPresentRequest): Result<MarkerKeysPresentReply, CoreStoreError> =
        exchange("storePort.markerKeysPresent", encode = { json("deviceId" to request.deviceId.value) }) {
            MarkerKeysPresentReply(list { it as String })
        }

    override suspend fun maxHrTs(request: MaxHrTsRequest): Result<MaxHrTsReply, CoreStoreError> =
        exchange("storePort.maxHrTs", encode = { JSONObject() }) {
            MaxHrTsReply(integer(get("value")))
        }

    override suspend fun maxHrTsInWindow(request: MaxHrTsInWindowRequest): Result<MaxHrTsInWindowReply, CoreStoreError> =
        exchange("storePort.maxHrTsInWindow",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
            ) },
        ) {
            MaxHrTsInWindowReply(integer(get("value")))
        }

    override suspend fun metricKeys(request: MetricKeysRequest): Result<MetricKeysReply, CoreStoreError> =
        exchange("storePort.metricKeys", encode = { json("deviceId" to request.deviceId.value) }) {
            MetricKeysReply(list { it as String })
        }

    override suspend fun metricSeries(request: MetricSeriesRequest): Result<MetricSeriesReply, CoreStoreError> =
        exchange("storePort.metricSeries",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "key" to request.key.value,
                "from" to request.from.value.toString(),
                "to" to request.to.value.toString(),
            ) },
        ) {
            MetricSeriesReply(list { (it as JSONObject).metricSeriesRow() })
        }

    override suspend fun metricSeriesCount(request: MetricSeriesCountRequest): Result<MetricSeriesCountReply, CoreStoreError> =
        exchange("storePort.metricSeriesCount", encode = { json("deviceId" to request.deviceId.value) }) {
            MetricSeriesCountReply(int(get("value")))
        }

    override suspend fun metricSeriesFlow(request: MetricSeriesFlowRequest): Result<MetricSeriesFlowReply, CoreStoreError> =
        exchange("storePort.metricSeriesFlow",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "key" to request.key.value,
                "from" to request.from.value.toString(),
                "to" to request.to.value.toString(),
            ) },
        ) {
            MetricSeriesFlowReply(list { (it as JSONObject).metricSeriesRow() })
        }

    override suspend fun metricSeriesKeyCount(request: MetricSeriesKeyCountRequest): Result<MetricSeriesKeyCountReply, CoreStoreError> =
        exchange("storePort.metricSeriesKeyCount", encode = { json("deviceId" to request.deviceId.value, "key" to request.key.value) }) {
            MetricSeriesKeyCountReply(int(get("value")))
        }

    override suspend fun motionNightEpochs(request: MotionNightEpochsRequest): Result<MotionNightEpochsReply, CoreStoreError> =
        exchange("storePort.motionNightEpochs",
            encode = { json(
                "owner" to request.owner.value,
                "day" to request.day.value.toString(),
                "zone" to request.zone.id,
            ) },
        ) {
            MotionNightEpochsReply(list { (it as JSONObject).sleepEpoch() })
        }

    override suspend fun ppgHrSamples(request: PpgHrSamplesRequest): Result<PpgHrSamplesReply, CoreStoreError> =
        exchange("storePort.ppgHrSamples",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            PpgHrSamplesReply(list { (it as JSONObject).ppgHrSample() })
        }

    override suspend fun ppgWaveformSamples(request: PpgWaveformSamplesRequest): Result<PpgWaveformSamplesReply, CoreStoreError> =
        exchange("storePort.ppgWaveformSamples",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            PpgWaveformSamplesReply(list { (it as JSONObject).ppgWaveformSampleEntity() })
        }

    override suspend fun pushDevices(request: PushDevicesRequest): Result<PushDevicesReply, CoreStoreError> =
        exchange("storePort.pushDevices", encode = { json("capabilities" to request.capabilities.jsonRow()) }) {
            PushDevicesReply(list { (it as JSONObject).pushDeviceSummary() })
        }

    override suspend fun pushPage(request: PushPageRequest): Result<PushPageReply, CoreStoreError> =
        exchange("storePort.pushPage",
            encode = { json(
                "table" to request.table.wireName,
                "device" to request.device.value,
                "after" to request.after.value,
                "limit" to request.limit.value,
            ) },
        ) {
            PushPageReply(list { (it as JSONObject).appendPayload() })
        }

    override suspend fun pushRecord(request: PushRecordRequest): Result<PushRecordReply, CoreStoreError> =
        exchange("storePort.pushRecord",
            encode = { json(
                "table" to request.table.wireName,
                "device" to request.device.value,
                "rowId" to request.rowId.value,
            ) },
        ) {
            PushRecordReply(nullableValue()?.let { (it as JSONObject).appendPayload() })
        }

    override suspend fun pushWindow(request: PushWindowRequest): Result<PushWindowReply, CoreStoreError> =
        exchange("storePort.pushWindow",
            encode = { json(
                "table" to request.table.wireName,
                "device" to request.device.value,
                "window" to request.window.jsonRow(),
                "limit" to request.limit.value,
            ) },
        ) {
            PushWindowReply(list { (it as JSONObject).mutablePayload() })
        }

    override suspend fun rawHrSamples(request: RawHrSamplesRequest): Result<RawHrSamplesReply, CoreStoreError> =
        exchange("storePort.rawHrSamples",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            RawHrSamplesReply(list { (it as JSONObject).hrSample() })
        }

    override suspend fun rawRrIntervals(request: RawRrIntervalsRequest): Result<RawRrIntervalsReply, CoreStoreError> =
        exchange("storePort.rawRrIntervals",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            RawRrIntervalsReply(list { (it as JSONObject).rrInterval() })
        }

    override suspend fun rawSampleCountsByDevice(request: RawSampleCountsByDeviceRequest): Result<RawSampleCountsByDeviceReply, CoreStoreError> =
        exchange("storePort.rawSampleCountsByDevice", encode = { json("from" to request.from.value, "to" to request.to.value) }) {
            RawSampleCountsByDeviceReply(list { (it as JSONObject).deviceSampleCount() })
        }

    override suspend fun reassignAppleDaily(request: ReassignAppleDailyRequest): Result<ReassignAppleDailyReply, CoreStoreError> =
        mutation("storePort.reassignAppleDaily") {
            json("from" to request.from.value, "to" to request.to.value)
        }.map(::ReassignAppleDailyReply)

    override suspend fun reassignWorkoutsBySource(request: ReassignWorkoutsBySourceRequest): Result<ReassignWorkoutsBySourceReply, CoreStoreError> =
        mutation("storePort.reassignWorkoutsBySource") {
            json("from" to request.from.value, "to" to request.to.value, "source" to request.source)
        }.map(::ReassignWorkoutsBySourceReply)

    override suspend fun recentDaysFlow(request: RecentDaysFlowRequest): Result<RecentDaysFlowReply, CoreStoreError> =
        exchange("storePort.recentDaysFlow", encode = { json("deviceId" to request.deviceId.value, "limit" to request.limit) }) {
            RecentDaysFlowReply(list { (it as JSONObject).dailyMetric() })
        }

    override suspend fun recentLiveSessions(request: RecentLiveSessionsRequest): Result<RecentLiveSessionsReply, CoreStoreError> =
        exchange("storePort.recentLiveSessions", encode = { json("deviceId" to request.deviceId.value, "limit" to request.limit) }) {
            RecentLiveSessionsReply(list { (it as JSONObject).liveSessionRow() })
        }

    override suspend fun respSamples(request: RespSamplesRequest): Result<RespSamplesReply, CoreStoreError> =
        exchange("storePort.respSamples",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            RespSamplesReply(list { (it as JSONObject).respSample() })
        }

    override suspend fun rrIntervals(request: RrIntervalsRequest): Result<RrIntervalsReply, CoreStoreError> =
        exchange("storePort.rrIntervals",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            RrIntervalsReply(list { (it as JSONObject).rrInterval() })
        }

    override suspend fun rrTimed(request: RrTimedRequest): Result<RrTimedReply, CoreStoreError> =
        exchange("storePort.rrTimed",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            RrTimedReply(list { (it as JSONObject).rrTimedRow() })
        }

    override suspend fun scoreInputSource(request: ScoreInputSourceRequest): Result<ScoreInputSourceReply, CoreStoreError> =
        exchange("storePort.scoreInputSource",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "day" to request.day.value.toString(),
                "key" to request.key.value,
            ) },
        ) {
            ScoreInputSourceReply(nullableValue()?.let { it as String })
        }

    override suspend fun sessionMotionJson(request: SessionMotionJsonRequest): Result<SessionMotionJsonReply, CoreStoreError> =
        exchange("storePort.sessionMotionJson", encode = { json("deviceId" to request.deviceId.value, "sessionStart" to request.sessionStart.value) }) {
            SessionMotionJsonReply(nullableValue()?.let { it as String })
        }

    override suspend fun sessionSleepStateJson(request: SessionSleepStateJsonRequest): Result<SessionSleepStateJsonReply, CoreStoreError> =
        exchange("storePort.sessionSleepStateJson", encode = { json("deviceId" to request.deviceId.value, "sessionStart" to request.sessionStart.value) }) {
            SessionSleepStateJsonReply(nullableValue()?.let { it as String })
        }

    override suspend fun setDayOwner(request: SetDayOwnerRequest): Result<SetDayOwnerReply, CoreStoreError> =
        mutation("storePort.setDayOwner") {
            json("row" to request.row.jsonRow())
        }.map(::SetDayOwnerReply)

    override suspend fun skinTempSamples(request: SkinTempSamplesRequest): Result<SkinTempSamplesReply, CoreStoreError> =
        exchange("storePort.skinTempSamples",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            SkinTempSamplesReply(list { (it as JSONObject).skinTempSample() })
        }

    override suspend fun sleepSession(request: SleepSessionRequest): Result<SleepSessionReply, CoreStoreError> =
        exchange("storePort.sleepSession", encode = { json("deviceId" to request.deviceId.value, "startTs" to request.startTs.value) }) {
            SleepSessionReply(nullableValue()?.let { (it as JSONObject).sleepSession() })
        }

    override suspend fun sleepSessions(request: SleepSessionsRequest): Result<SleepSessionsReply, CoreStoreError> =
        exchange("storePort.sleepSessions",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            SleepSessionsReply(list { (it as JSONObject).sleepSession() })
        }

    override suspend fun sleepStateSamples(request: SleepStateSamplesRequest): Result<SleepStateSamplesReply, CoreStoreError> =
        exchange("storePort.sleepStateSamples",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            SleepStateSamplesReply(list { (it as JSONObject).sleepStateSampleEntity() })
        }

    override suspend fun spo2Samples(request: Spo2SamplesRequest): Result<Spo2SamplesReply, CoreStoreError> =
        exchange("storePort.spo2Samples",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            Spo2SamplesReply(list { (it as JSONObject).spo2Sample() })
        }

    override suspend fun stepSampleBefore(request: StepSampleBeforeRequest): Result<StepSampleBeforeReply, CoreStoreError> =
        exchange("storePort.stepSampleBefore", encode = { json("deviceId" to request.deviceId.value, "onset" to request.onset.value) }) {
            StepSampleBeforeReply(nullableValue()?.let { (it as JSONObject).stepSample() })
        }

    override suspend fun stepSamples(request: StepSamplesRequest): Result<StepSamplesReply, CoreStoreError> =
        exchange("storePort.stepSamples",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            StepSamplesReply(list { (it as JSONObject).stepSample() })
        }

    override suspend fun stepSamplesPage(request: StepSamplesPageRequest): Result<StepSamplesPageReply, CoreStoreError> =
        exchange("storePort.stepSamplesPage",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "afterExclusive" to request.afterExclusive.value,
                "endExclusive" to request.endExclusive.value,
                "limit" to request.limit,
            ) },
        ) {
            StepSamplesPageReply(list { (it as JSONObject).stepSample() })
        }

    override suspend fun streamPresence(request: StreamPresenceRequest): Result<StreamPresenceReply, CoreStoreError> =
        exchange("storePort.streamPresence",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
            ) },
        ) {
            StreamPresenceReply((get("value") as JSONObject).streamPresence())
        }

    override suspend fun sumWorkoutSteps(request: SumWorkoutStepsRequest): Result<SumWorkoutStepsReply, CoreStoreError> =
        exchange("storePort.sumWorkoutSteps",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
            ) },
        ) {
            SumWorkoutStepsReply(int(get("value")))
        }

    override suspend fun undoDeleteSleepSession(request: UndoDeleteSleepSessionRequest): Result<UndoDeleteSleepSessionReply, CoreStoreError> =
        mutation("storePort.undoDeleteSleepSession") {
            json("session" to request.session.jsonRow())
        }.map(::UndoDeleteSleepSessionReply)

    override suspend fun updateSessionMotion(request: UpdateSessionMotionRequest): Result<UpdateSessionMotionReply, CoreStoreError> =
        exchange("storePort.updateSessionMotion",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "sessionStart" to request.sessionStart.value,
                "json" to request.json?.value,
            ) },
            changed = { it.value > 0 },
        ) {
            UpdateSessionMotionReply(int(get("value")))
        }

    override suspend fun updateSessionSleepState(request: UpdateSessionSleepStateRequest): Result<UpdateSessionSleepStateReply, CoreStoreError> =
        exchange("storePort.updateSessionSleepState",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "sessionStart" to request.sessionStart.value,
                "json" to request.json?.value,
            ) },
            changed = { it.value > 0 },
        ) {
            UpdateSessionSleepStateReply(int(get("value")))
        }

    override suspend fun updateSleepSession(request: UpdateSleepSessionRequest): Result<UpdateSleepSessionReply, CoreStoreError> =
        exchange("storePort.updateSleepSession",
            encode = { json("row" to request.row.jsonRow()) },
            changed = { it.value > 0 },
        ) {
            UpdateSleepSessionReply(int(get("value")))
        }

    override suspend fun upsertAppleDaily(request: UpsertAppleDailyRequest): Result<UpsertAppleDailyReply, CoreStoreError> =
        mutation("storePort.upsertAppleDaily") {
            json("rows" to request.rows.array { it.jsonRow() })
        }.map(::UpsertAppleDailyReply)

    override suspend fun upsertDailyMetrics(request: UpsertDailyMetricsRequest): Result<UpsertDailyMetricsReply, CoreStoreError> =
        mutation("storePort.upsertDailyMetrics") {
            json("rows" to request.rows.array { it.jsonRow() })
        }.map(::UpsertDailyMetricsReply)

    override suspend fun upsertDevice(request: UpsertDeviceRequest): Result<UpsertDeviceReply, CoreStoreError> =
        mutation("storePort.upsertDevice") {
            json("device" to request.device.jsonRow())
        }.map(::UpsertDeviceReply)

    override suspend fun upsertMetricSeries(request: UpsertMetricSeriesRequest): Result<UpsertMetricSeriesReply, CoreStoreError> =
        mutation("storePort.upsertMetricSeries") {
            json("rows" to request.rows.array { it.jsonRow() })
        }.map(::UpsertMetricSeriesReply)

    override suspend fun upsertScoreInputProvenance(request: UpsertScoreInputProvenanceRequest): Result<UpsertScoreInputProvenanceReply, CoreStoreError> =
        mutation("storePort.upsertScoreInputProvenance") {
            json("rows" to request.rows.array { it.jsonRow() })
        }.map(::UpsertScoreInputProvenanceReply)

    override suspend fun upsertSleepSessions(request: UpsertSleepSessionsRequest): Result<UpsertSleepSessionsReply, CoreStoreError> =
        mutation("storePort.upsertSleepSessions") {
            json("rows" to request.rows.array { it.jsonRow() })
        }.map(::UpsertSleepSessionsReply)

    override suspend fun upsertWorkouts(request: UpsertWorkoutsRequest): Result<UpsertWorkoutsReply, CoreStoreError> =
        mutation("storePort.upsertWorkouts") {
            json("rows" to request.rows.array { it.jsonRow() }).apply {
                if (request.replacingHealthConnectTitles.isNotEmpty()) {
                    put("replacingHealthConnectTitles", request.replacingHealthConnectTitles.array { it.jsonRow() })
                }
            }
        }.map(::UpsertWorkoutsReply)

    override suspend fun v18AuxSamples(request: V18AuxSamplesRequest): Result<V18AuxSamplesReply, CoreStoreError> =
        exchange("storePort.v18AuxSamples",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            V18AuxSamplesReply(list { (it as JSONObject).v18AuxSampleEntity() })
        }

    override suspend fun whoop4RrIntervals(request: Whoop4RrIntervalsRequest): Result<Whoop4RrIntervalsReply, CoreStoreError> =
        exchange("storePort.whoop4RrIntervals",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            Whoop4RrIntervalsReply(list { (it as JSONObject).rrInterval() })
        }

    override suspend fun whoop5RrIntervals(request: Whoop5RrIntervalsRequest): Result<Whoop5RrIntervalsReply, CoreStoreError> =
        exchange("storePort.whoop5RrIntervals",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            Whoop5RrIntervalsReply(list { (it as JSONObject).rrInterval() })
        }

    // The caller holds the reader scope. Opening a store or switching threads here could deadlock.
    override suspend fun workoutOccupied(request: WorkoutOccupiedRequest): Result<WorkoutOccupiedReply, CoreStoreError> {
        kotlin.coroutines.coroutineContext.ensureActive()
        // CoreRuntime checks the reader generation on both sides of the native call.
        val payload = json(
            "owner" to request.owner.value,
            "start" to request.start.value,
            "sport" to request.sport.value,
            "track" to request.track.wireName,
            "detectedStart" to request.detectedStart.value,
            "generation" to request.generation.value,
        ).payload()
        val raw = try {
            CoreRuntime.call("storePort.workoutOccupied", payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: UnsatisfiedLinkError) {
            return Result.Err(CoreStoreError.Unavailable)
        } catch (_: IllegalStateException) {
            return Result.Err(CoreStoreError.Refused)
        } catch (_: Exception) {
            return Result.Err(CoreStoreError.Storage)
        } ?: return Result.Err(CoreStoreError.Unavailable)
        return decodeWorkoutOccupiedReply(raw)
    }

    override suspend fun workouts(request: WorkoutsRequest): Result<WorkoutsReply, CoreStoreError> =
        exchange("storePort.workouts",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            WorkoutsReply(list { (it as JSONObject).workoutRow() })
        }

    override suspend fun workoutsCount(request: WorkoutsCountRequest): Result<WorkoutsCountReply, CoreStoreError> =
        exchange("storePort.workoutsCount",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "from" to request.from.value,
                "to" to request.to.value,
            ) },
        ) {
            WorkoutsCountReply(int(get("value")))
        }

    override suspend fun workoutsPage(request: WorkoutsPageRequest): Result<WorkoutsPageReply, CoreStoreError> =
        exchange("storePort.workoutsPage",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "afterTs" to request.afterTs,
                "afterSport" to request.afterSport,
                "to" to request.to.value,
                "limit" to request.limit,
            ) },
        ) {
            WorkoutsPageReply(list { (it as JSONObject).workoutRow() })
        }

    override suspend fun dismissDetected(request: DismissDetectedRequest): Result<DismissalReceipt, CoreStoreError> =
        exchange("storePort.dismissDetected",
            encode = { json(
                "deviceId" to request.deviceId.value,
                "startTs" to request.startTs.value,
                "sport" to request.sport,
                "dismissedAt" to request.dismissedAt.value,
            ) },
            changed = { it.changed },
        ) {
            DismissalReceipt(get("changed") as Boolean, get("dismissed") as Boolean)
        }
}

// JSONObject can silently collapse duplicate keys. Only a single literal Boolean can authorize a write.
private val occupancyAnswer = Regex("""[ \t\r\n]*\{[ \t\r\n]*"value"[ \t\r\n]*:[ \t\r\n]*(true|false)[ \t\r\n]*\}[ \t\r\n]*""")

internal fun decodeWorkoutOccupiedReply(raw: String): Result<WorkoutOccupiedReply, CoreStoreError> {
    occupancyAnswer.matchEntire(raw)?.let {
        return Result.Ok(WorkoutOccupiedReply(it.groupValues[1] == "true"))
    }
    return try {
        val input = JSONTokener(raw)
        val error = input.nextValue() as JSONObject
        require(input.nextClean() == '\u0000' && !error.has("value"))
        Result.Err(CoreStoreError.fromWireCode(error.get("error") as String))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        Result.Err(CoreStoreError.Decode)
    }
}
