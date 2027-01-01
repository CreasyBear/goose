package com.noop.corebridge

import com.noop.biohack.BlockBootstrapResult
import com.noop.biohack.ConfounderType
import com.noop.biohack.DailyTrialObservation
import com.noop.biohack.EffectDirection
import com.noop.biohack.EvidenceEntry
import com.noop.biohack.FrozenTrialProtocol
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.ProtocolState
import com.noop.biohack.ProtocolTransition
import com.noop.biohack.TrialRecord
import com.noop.biohack.pk.DoseUnit
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** One trial wire format for the admitted bridge, backups and the app's BiohackJsonCodec. */
object TrialJsonCodec {
    fun parseDoseUnitStrict(raw: String): DoseUnit {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "DoseUnit must not be blank" }
        val normalized = trimmed.lowercase(Locale.US)
        return when (normalized) {
            "mcg", "ug", "µg" -> DoseUnit.MCG
            "mg" -> DoseUnit.MG
            "g", "gm" -> DoseUnit.G
            "ml" -> DoseUnit.ML
            "iu" -> DoseUnit.IU
            else -> DoseUnit.entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
                ?: throw IllegalArgumentException("Unrecognized DoseUnit: '$raw'")
        }
    }

    fun encodeBootstrap(r: BlockBootstrapResult): JSONObject = JSONObject().apply {
        put("metric", r.metric.name)
        put("pointEstimate", r.pointEstimate)
        put("ciLower95", r.ciLower95)
        put("ciUpper95", r.ciUpper95)
        put("baselineMeanResidual", r.baselineMeanResidual)
        put("activeMeanResidual", r.activeMeanResidual)
        put("baselineCount", r.baselineCount)
        put("activeCount", r.activeCount)
        put("blockLengthDays", r.blockLengthDays)
        put("bootstrapIterations", r.bootstrapIterations)
        put("practicalThreshold", r.practicalThreshold)
    }

    fun decodeBootstrap(o: JSONObject): BlockBootstrapResult = BlockBootstrapResult(
        metric = PrimaryMetric.valueOf(o.getString("metric")),
        pointEstimate = o.getDouble("pointEstimate"),
        ciLower95 = o.getDouble("ciLower95"),
        ciUpper95 = o.getDouble("ciUpper95"),
        baselineMeanResidual = o.getDouble("baselineMeanResidual"),
        activeMeanResidual = o.getDouble("activeMeanResidual"),
        baselineCount = o.getInt("baselineCount"),
        activeCount = o.getInt("activeCount"),
        blockLengthDays = o.getInt("blockLengthDays"),
        bootstrapIterations = o.getInt("bootstrapIterations"),
        practicalThreshold = o.getDouble("practicalThreshold"),
    )

    fun encodeEvidence(e: EvidenceEntry): String = encodeEvidenceObj(e).toString()

    private fun encodeEvidenceObj(e: EvidenceEntry): JSONObject = JSONObject().apply {
        put("evidenceId", e.evidenceId)
        put("trialId", e.trialId)
        put("hypothesisId", e.hypothesisId)
        put("compound", e.compound)
        put("doseMg", e.doseMg)
        if (e.doseUnit != DoseUnit.MG) put("doseUnit", e.doseUnit.name)
        put("primaryMetric", e.primaryMetric.name)
        put("expectedDirection", e.expectedDirection.name)
        put("verdict", e.verdict.name)
        put("effect", encodeBootstrap(e.effect))
        put("adherencePct", e.adherencePct)
        put("confounderOverlapPct", e.confounderOverlapPct)
        put("observedConfounders", JSONArray(e.observedConfounders.map { it.name }))
        put("washoutCleanDays", e.washoutCleanDays)
        put("auditedAtEpochSec", e.auditedAtEpochSec)
        put("rationale", e.rationale)
        put("singleBlockWarning", e.singleBlockWarning)
        put("requiresCrossover", e.requiresCrossover)
        // Written only when there are any, so that an entry from before is the same text again.
        if (e.leftOut > 0) put("leftOut", e.leftOut)
    }

    fun decodeEvidence(json: String): EvidenceEntry = decodeEvidenceObj(JSONObject(json))

    private fun decodeEvidenceObj(o: JSONObject): EvidenceEntry {
        val confArr = o.optJSONArray("observedConfounders")
        val confounders = buildSet {
            if (confArr != null) {
                for (i in 0 until confArr.length()) {
                    runCatching { ConfounderType.valueOf(confArr.getString(i)) }.getOrNull()?.let(::add)
                }
            }
        }
        val singleBlock = o.optBoolean("singleBlockWarning", false)
        return EvidenceEntry(
            evidenceId = o.getString("evidenceId"),
            trialId = o.getString("trialId"),
            hypothesisId = o.getString("hypothesisId"),
            compound = o.getString("compound"),
            doseMg = o.getDouble("doseMg"),
            doseUnit = trialUnit(o),
            primaryMetric = PrimaryMetric.valueOf(o.getString("primaryMetric")),
            expectedDirection = EffectDirection.valueOf(o.getString("expectedDirection")),
            verdict = ProtocolState.valueOf(o.getString("verdict")),
            effect = decodeBootstrap(o.getJSONObject("effect")),
            adherencePct = o.getDouble("adherencePct"),
            confounderOverlapPct = o.getDouble("confounderOverlapPct"),
            observedConfounders = confounders,
            washoutCleanDays = o.getInt("washoutCleanDays"),
            auditedAtEpochSec = o.getLong("auditedAtEpochSec"),
            rationale = o.optString("rationale", ""),
            singleBlockWarning = singleBlock,
            requiresCrossover = o.optBoolean("requiresCrossover", singleBlock),
            leftOut = o.optInt("leftOut", 0),
        )
    }

    /** The unit of a trial's dose. It is only written when it is not mg, which every trial had before. */
    private fun trialUnit(o: JSONObject): DoseUnit =
        if (o.isNull("doseUnit") || o.getString("doseUnit").isBlank()) DoseUnit.MG else parseDoseUnitStrict(o.getString("doseUnit"))

    /**
     * What came of a trial, with the plan as far as this phone knows it. Its links to a program are the core's alone, and the core
     * changes no plan that it has stored.
     */
    fun encodeTrial(t: TrialRecord): String = JSONObject().apply {
        val p = t.protocol
        put("protocol", JSONObject().apply {
            put("trialId", p.trialId)
            put("hypothesisId", p.hypothesisId)
            put("hypothesisStatement", p.hypothesisStatement)
            put("competingHypothesis", p.competingHypothesis)
            put("compound", p.compound)
            put("doseMg", p.doseMg)
            if (p.doseUnit != DoseUnit.MG) put("doseUnit", p.doseUnit.name)
            put("timingRule", p.timingRule)
            put("primaryMetric", p.primaryMetric.name)
            put("expectedDirection", p.expectedDirection.name)
            put("baselineDaysRequired", p.baselineDaysRequired)
            put("activeDaysRequired", p.activeDaysRequired)
            put("washoutDays", p.washoutDays)
            put("minAdherencePct", p.minAdherencePct)
            put("maxConfounderOverlapPct", p.maxConfounderOverlapPct)
            put("frozenAtEpochSec", p.frozenAtEpochSec)
            put("notes", p.notes)
            put("crossoverBlocks", p.crossoverBlocks)
        })
        put("state", t.state.name)
        put("baselineObservations", encodeObsList(t.baselineObservations))
        put("activeObservations", encodeObsList(t.activeObservations))
        put("washoutObservations", encodeObsList(t.washoutObservations))
        put("washoutBreachCount", t.washoutBreachCount)
        t.evidence?.let { put("evidence", encodeEvidenceObj(it)) }
        put("transitions", JSONArray().apply {
            t.transitions.forEach { tr ->
                put(JSONObject().apply {
                    put("from", tr.from.name)
                    put("to", tr.to.name)
                    put("timestampSec", tr.timestampSec)
                    put("note", tr.note)
                })
            }
        })
    }.toString()

    fun decodeTrial(json: String): TrialRecord {
        val o = JSONObject(json)
        val po = o.getJSONObject("protocol")
        val protocol = FrozenTrialProtocol(
            trialId = po.getString("trialId"),
            hypothesisId = po.getString("hypothesisId"),
            hypothesisStatement = po.optString("hypothesisStatement", ""),
            competingHypothesis = po.optString("competingHypothesis", ""),
            compound = po.getString("compound"),
            doseMg = po.getDouble("doseMg"),
            doseUnit = trialUnit(po),
            timingRule = po.optString("timingRule", ""),
            primaryMetric = PrimaryMetric.valueOf(po.getString("primaryMetric")),
            expectedDirection = EffectDirection.valueOf(po.getString("expectedDirection")),
            baselineDaysRequired = po.getInt("baselineDaysRequired"),
            activeDaysRequired = po.getInt("activeDaysRequired"),
            washoutDays = po.getInt("washoutDays"),
            minAdherencePct = po.getDouble("minAdherencePct"),
            maxConfounderOverlapPct = po.getDouble("maxConfounderOverlapPct"),
            frozenAtEpochSec = po.getLong("frozenAtEpochSec"),
            notes = po.optString("notes", ""),
            crossoverBlocks = po.optInt("crossoverBlocks", 1),
        )
        val transitionsArr = o.optJSONArray("transitions")
        val transitions = buildList {
            if (transitionsArr != null) {
                for (i in 0 until transitionsArr.length()) {
                    val tr = transitionsArr.getJSONObject(i)
                    add(
                        ProtocolTransition(
                            from = ProtocolState.valueOf(tr.getString("from")),
                            to = ProtocolState.valueOf(tr.getString("to")),
                            timestampSec = tr.getLong("timestampSec"),
                            note = tr.optString("note", ""),
                        ),
                    )
                }
            }
        }
        return TrialRecord(
            protocol = protocol,
            state = ProtocolState.valueOf(o.getString("state")),
            baselineObservations = decodeObsList(o.optJSONArray("baselineObservations")),
            activeObservations = decodeObsList(o.optJSONArray("activeObservations")),
            washoutObservations = decodeObsList(o.optJSONArray("washoutObservations")),
            washoutBreachCount = o.optInt("washoutBreachCount", 0),
            evidence = if (o.has("evidence")) decodeEvidenceObj(o.getJSONObject("evidence")) else null,
            transitions = transitions,
        )
    }

    private fun encodeObsList(list: List<DailyTrialObservation>): JSONArray = JSONArray().apply {
        list.forEach { obs ->
            put(JSONObject().apply {
                put("date", obs.date)
                put("metricValue", obs.metricValue)
                if (obs.doseTaken != null) put("doseTaken", obs.doseTaken)
                put("confounders", JSONArray(obs.confounders.map { it.name }))
            })
        }
    }

    private fun decodeObsList(arr: JSONArray?): List<DailyTrialObservation> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val confArr = o.optJSONArray("confounders")
                val confs = buildSet {
                    if (confArr != null) {
                        for (j in 0 until confArr.length()) {
                            runCatching { ConfounderType.valueOf(confArr.getString(j)) }.getOrNull()?.let(::add)
                        }
                    }
                }
                add(
                    DailyTrialObservation(
                        date = o.getString("date"),
                        metricValue = o.getDouble("metricValue"),
                        doseTaken = if (o.has("doseTaken")) o.getBoolean("doseTaken") else null,
                        confounders = confs,
                    ),
                )
            }
        }
    }
}
