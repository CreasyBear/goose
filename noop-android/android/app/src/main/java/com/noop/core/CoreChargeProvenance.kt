package com.noop.core

import com.noop.analytics.ChargeChallengerSummary
import com.noop.analytics.ChargeEvidence
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeReasonDetail
import com.noop.analytics.ChargeRecalSnapshot
import com.noop.analytics.ChargeTermBaselineProvenance
import com.noop.analytics.ChargeTermProvenance
import com.noop.analytics.ChargeTermSensitivity
import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only JNI bridge for `read.chargeProvenance` and `read.chargeProvenanceRange` (W5.4, #68).
 * Returns null on an unavailable or failed read; an empty range is a successful read.
 */
object CoreChargeProvenance {
    /** Maximum inclusive days accepted per `read.chargeProvenanceRange` call (matches Swift cap). */
    const val MAX_RANGE_DAYS: Int = 400

    fun forDayResult(day: String, cache: CoreReadCache = CoreReadCache.shared): ReadResult<ChargeProvenance> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.chargeProvenance", wireCode = "unavailable")
        }
        return CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.chargeProvenance", day),
            cache = cache,
            estimateBytes = { 1024L },
            ttlMs = { prov ->
                if (prov.reason == "sleep_unsettled" || day == CoreReadCache.dayBoundaryProvider()) {
                    CoreRead.TIME_SENSITIVE_DAY_TTL_MS
                } else {
                    null
                }
            },
        ) {
            val payload = JSONObject().put("day", day).toString()
            CoreJniReply.decodeObject(
                op = "read.chargeProvenance",
                call = { CoreRuntime.call("read.chargeProvenance", payload) },
            ) { o ->
                ReadResult.Ready(parseObject(o))
            }
        }
    }

    fun forDay(day: String): ChargeProvenance? = forDayResult(day).valueOrNull()

    internal fun forDayCached(
        day: String,
        cache: CoreReadCache = CoreReadCache.shared,
        loader: () -> ChargeProvenance?,
    ): ChargeProvenance? = cache.getOrCompute(
        key = CoreReadCache.key("read.chargeProvenance", day),
        estimateBytes = { 1024L },
        ttlMs = { prov ->
            if (prov.reason == "sleep_unsettled" || day == CoreReadCache.dayBoundaryProvider()) {
                CoreRead.TIME_SENSITIVE_DAY_TTL_MS
            } else {
                null
            }
        },
        loader = loader,
    )

    fun forRangeResult(
        from: String,
        to: String,
        cache: CoreReadCache = CoreReadCache.shared,
    ): ReadResult<List<ChargeProvenance>> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.chargeProvenanceRange", wireCode = "unavailable")
        }
        return CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.chargeProvenanceRange", "$from..$to"),
            cache = cache,
            estimateBytes = { list -> 256L + list.size * 768L },
            ttlMs = { list ->
                val today = CoreReadCache.dayBoundaryProvider()
                val includesToday = today >= from && today <= to
                if (includesToday || list.any { it.reason == "sleep_unsettled" }) {
                    CoreRead.TIME_SENSITIVE_DAY_TTL_MS
                } else {
                    null
                }
            },
        ) {
            val payload = JSONObject().put("from", from).put("to", to).toString()
            CoreJniReply.decodeArray(
                op = "read.chargeProvenanceRange",
                call = { CoreRuntime.call("read.chargeProvenanceRange", payload) },
            ) { arr ->
                ReadResult.Ready((0 until arr.length()).map { idx -> parseObject(arr.getJSONObject(idx)) })
            }
        }
    }

    fun forRange(from: String, to: String): List<ChargeProvenance>? = forRangeResult(from, to).valueOrNull()

    internal fun forRangeCached(
        from: String,
        to: String,
        cache: CoreReadCache = CoreReadCache.shared,
        loader: () -> List<ChargeProvenance>?,
    ): List<ChargeProvenance>? = cache.getOrCompute(
        key = CoreReadCache.key("read.chargeProvenanceRange", "$from..$to"),
        estimateBytes = { list -> 256L + list.size * 768L },
        ttlMs = { list ->
            val today = CoreReadCache.dayBoundaryProvider()
            val includesToday = today >= from && today <= to
            if (includesToday || list.any { it.reason == "sleep_unsettled" }) {
                CoreRead.TIME_SENSITIVE_DAY_TTL_MS
            } else {
                null
            }
        },
        loader = loader,
    )

    /**
     * Reads provenance across an arbitrary inclusive day span `[from, to]` by chunking into
     * `ceil(D / MAX_RANGE_DAYS)` bounded range calls (preserving the 400-day native cap, F11/P09).
     */
    fun forWideRange(
        from: String,
        to: String,
        rangeReader: (String, String) -> List<ChargeProvenance>? = ::forRange,
    ): List<ChargeProvenance>? {
        val chunks = chunkDayRange(from, to, MAX_RANGE_DAYS)
        if (chunks.isEmpty()) return emptyList()
        val out = ArrayList<ChargeProvenance>()
        for ((cFrom, cTo) in chunks) {
            val part = rangeReader(cFrom, cTo) ?: return null
            out.addAll(part)
        }
        return out
    }

    /** Splits inclusive ISO date range `[from, to]` into contiguous chunks of at most [maxDays] days. */
    internal fun chunkDayRange(from: String, to: String, maxDays: Int = MAX_RANGE_DAYS): List<Pair<String, String>> {
        require(maxDays >= 1) { "maxDays must be >= 1" }
        val start = runCatching { java.time.LocalDate.parse(from) }.getOrNull() ?: return emptyList()
        val end = runCatching { java.time.LocalDate.parse(to) }.getOrNull() ?: return emptyList()
        if (start.isAfter(end)) return emptyList()
        val chunks = ArrayList<Pair<String, String>>()
        var cur = start
        while (!cur.isAfter(end)) {
            val chunkEnd = cur.plusDays((maxDays - 1).toLong()).let { if (it.isAfter(end)) end else it }
            chunks.add(cur.toString() to chunkEnd.toString())
            cur = chunkEnd.plusDays(1L)
        }
        return chunks
    }

    internal fun parseOne(json: String): ChargeProvenance? = runCatching {
        if (json == "null" || json.isBlank()) return null
        val o = JSONObject(json)
        if (o.has("error")) return null
        parseObject(o)
    }.getOrNull()

    internal fun parseList(json: String): List<ChargeProvenance>? = runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).map { idx -> parseObject(arr.getJSONObject(idx)) }
    }.getOrNull()

    private fun parseObject(o: JSONObject): ChargeProvenance {
        fun optStr(obj: JSONObject, key: String): String? =
            if (obj.has(key) && !obj.isNull(key)) obj.optString(key).takeIf { it.isNotEmpty() } else null

        fun optDbl(obj: JSONObject, key: String): Double? =
            if (obj.has(key) && !obj.isNull(key)) obj.optDouble(key).takeIf { it.isFinite() } else null

        fun optIntVal(obj: JSONObject, key: String): Int? =
            if (obj.has(key) && !obj.isNull(key)) obj.optInt(key) else null

        fun optStrList(obj: JSONObject, key: String): List<String> {
            val arr = obj.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotEmpty() } }
        }

        val reasonDetail = o.optJSONObject("reasonDetail")?.let { rd ->
            ChargeReasonDetail(
                have = rd.optInt("have", 0),
                need = rd.optInt("need", 4),
                epochDay = optStr(rd, "epochDay"),
            )
        }

        val evidenceObj = o.optJSONObject("evidence")
        val evidence = if (evidenceObj != null) {
            ChargeEvidence(
                hrvWindowsValid = optIntVal(evidenceObj, "hrvWindowsValid"),
                stagingCoverage = optDbl(evidenceObj, "stagingCoverage"),
                correctedBeatFrac = optDbl(evidenceObj, "correctedBeatFrac"),
            )
        } else ChargeEvidence.EMPTY

        val termsArr = o.optJSONArray("terms") ?: JSONArray()
        val terms = (0 until termsArr.length()).mapNotNull { i ->
            val t = termsArr.optJSONObject(i) ?: return@mapNotNull null
            val b = t.optJSONObject("baseline")?.let { bo ->
                ChargeTermBaselineProvenance(
                    meanFold = bo.optDouble("meanFold", 0.0),
                    meanDisplay = bo.optDouble("meanDisplay", 0.0),
                    spread = bo.optDouble("spread", 0.0),
                    sigmaFold = bo.optDouble("sigmaFold", 0.0),
                    sigmaDisplayPlus = bo.optDouble("sigmaDisplayPlus", 0.0),
                    domain = bo.optString("domain", "linear"),
                    nightsUsed = bo.optInt("nightsUsed", 0),
                    ageDays = bo.optInt("ageDays", 0),
                    status = bo.optString("status", "calibrating"),
                )
            }
            val sens = t.optJSONObject("sensitivity")?.let { so ->
                ChargeTermSensitivity(
                    plus1Sigma = optDbl(so, "plus1Sigma"),
                    minus1Sigma = optDbl(so, "minus1Sigma"),
                    plusReason = optStr(so, "plusReason"),
                    minusReason = optStr(so, "minusReason"),
                )
            }
            ChargeTermProvenance(
                id = t.optString("id", ""),
                unit = t.optString("unit", ""),
                quality = t.optString("quality", "absent"),
                qualityCode = t.optInt("qualityCode", 0),
                value = optDbl(t, "value"),
                baseline = b,
                rawZ = optDbl(t, "rawZ"),
                saturatedZ = optDbl(t, "saturatedZ"),
                nominalWeight = t.optDouble("nominalWeight", 0.0),
                effectiveWeight = optDbl(t, "effectiveWeight"),
                sensitivity = sens,
                refusalSubreason = optStr(t, "refusalSubreason"),
            )
        }

        val challengers = o.optJSONObject("challengers")?.let { ch ->
            val a = ch.optJSONObject("lnRmssd7v60")?.let { ao ->
                ChargeChallengerSummary.LnRmssd7v60(
                    z = ao.optDouble("z", 0.0),
                    band = ao.optString("band", "within"),
                    bandCode = ao.optInt("bandCode", 0),
                    n7 = ao.optInt("n7", 0),
                    n60 = ao.optInt("n60", 0),
                    m7 = ao.optDouble("m7", 0.0),
                    m60 = ao.optDouble("m60", 0.0),
                    sd60 = ao.optDouble("sd60", 0.0),
                )
            }
            val b = ch.optJSONObject("madDeadzone")?.let { bo ->
                ChargeChallengerSummary.MadDeadzone(
                    z = bo.optDouble("z", 0.0),
                    shadowScore = bo.optDouble("shadowScore", 0.0),
                    nHrv = bo.optInt("nHrv", 0),
                    nRhr = bo.optInt("nRhr", 0),
                    nResp = bo.optInt("nResp", 0),
                )
            }
            if (a != null || b != null) ChargeChallengerSummary(a, b) else null
        }

        val recalSnapshot = o.optJSONObject("recalSnapshot")?.let { rs ->
            fun parseMetric(key: String): ChargeRecalSnapshot.Metric? = rs.optJSONObject(key)?.let { m ->
                ChargeRecalSnapshot.Metric(
                    mu = m.optDouble("mu", 0.0),
                    sd = m.optDouble("sd", 0.0),
                    n = m.optInt("n", 0),
                    st = m.optString("st", "calibrating"),
                )
            }
            ChargeRecalSnapshot(
                epochDay = rs.optString("epochDay", ""),
                hrv = parseMetric("hrv"),
                rhr = parseMetric("rhr"),
                resp = parseMetric("resp"),
                skin = parseMetric("skin"),
            )
        }

        return ChargeProvenance(
            day = o.getString("day"),
            state = o.getString("state"),
            modelVersion = optStr(o, "modelVersion"),
            modelOrdinal = optIntVal(o, "modelOrdinal"),
            constantsFingerprint = optStr(o, "constantsFingerprint"),
            scoreRaw = optDbl(o, "scoreRaw"),
            preCapRaw = optDbl(o, "preCapRaw"),
            displayInt = optIntVal(o, "displayInt"),
            band = optStr(o, "band"),
            reason = o.getString("reason"),
            reasonCode = o.getInt("reasonCode"),
            reasonDetail = reasonDetail,
            confidence = o.optString("confidence", "none"),
            confidenceCode = o.optInt("confidenceCode", 0),
            lowCausesMask = o.optInt("lowCausesMask", 0),
            lowCauses = optStrList(o, "lowCauses"),
            flagsMask = o.optInt("flagsMask", 0),
            flags = optStrList(o, "flags"),
            compositeZ = optDbl(o, "compositeZ"),
            anchorDay = optStr(o, "anchorDay"),
            hrvEpochDay = optStr(o, "hrvEpochDay"),
            recoveryEpochDay = optStr(o, "recoveryEpochDay"),
            evidence = evidence,
            terms = terms,
            challengers = challengers,
            recalSnapshot = recalSnapshot,
        )
    }
}
