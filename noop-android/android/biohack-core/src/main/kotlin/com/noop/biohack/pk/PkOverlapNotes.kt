package com.noop.biohack.pk

import com.noop.biohack.DoseEvent
import java.util.Locale

/**
 * Observational overlap categories derived strictly from logged active compound windows and
 * existing clean-room FDA DailyMed / peer-reviewed clinical `qualitativeNotes`.
 *
 * Hard epistemic boundary:
 * - Zero medical/prescriptive advice, zero severity grades, zero TripSit/GPL interaction tables.
 * - Purely deterministic lookup over active time windows.
 */
enum class PkOverlapNoteKind {
    GLP1_ORAL_ABSORPTION_TIMING,
    MULTIPLE_STIMULANTS_PRE_SLEEP,
    ETHANOL_CNS_ACTIVE_OVERLAP,
}

/**
 * Active time window for one logged compound instance over an evaluation interval.
 */
data class PkActiveCompoundWindow(
    val compoundId: String,
    val compoundName: String,
    val route: Route,
    val takenAtEpochSec: Long,
    val activeStartEpochSec: Long,
    val activeEndEpochSec: Long,
    val category: PkCompoundCategory = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
    val qualitativeNotes: String = "",
    val provenanceCitation: String = "",
    val isStimulant: Boolean = false,
    val isCnsActive: Boolean = false,
) {
    init {
        require(compoundId.isNotBlank()) { "compoundId must not be blank" }
        require(activeEndEpochSec >= activeStartEpochSec) {
            "activeEndEpochSec ($activeEndEpochSec) must be >= activeStartEpochSec ($activeStartEpochSec)"
        }
    }
}

/**
 * Deterministic factual observation emitted when two or more active compound windows overlap
 * in a clinically documented timing context.
 */
data class PkOverlapNote(
    val kind: PkOverlapNoteKind,
    val compoundIds: List<String>,
    val overlapStartEpochSec: Long,
    val overlapEndEpochSec: Long,
    val headline: String,
    val detail: String,
    val citation: String,
)

/**
 * Pure deterministic lookup for observational active-window overlap notes using existing
 * clean-room FDA DailyMed & clinical `qualitativeNotes` from [PkCompoundCatalog].
 */
object PkOverlapNotes {

    const val OBSERVATIONAL_FOOTER: String =
        "Derived from logged active windows and label reference notes — observational only, not medical advice."

    const val PRE_SLEEP_STIMULANT_WINDOW_SEC: Long = 6L * 3_600L

    private val KNOWN_STIMULANT_IDS: Set<String> = setOf(
        PkCompoundCatalog.CAFFEINE.id,
        PkCompoundCatalog.NICOTINE_BUCCAL.id,
    )

    private val KNOWN_CNS_ACTIVE_IDS: Set<String> = setOf(
        PkCompoundCatalog.CAFFEINE.id,
        PkCompoundCatalog.L_THEANINE.id,
        PkCompoundCatalog.MELATONIN_IR.id,
        PkCompoundCatalog.MELATONIN_ER.id,
        PkCompoundCatalog.ALPHA_GPC.id,
        PkCompoundCatalog.L_TYROSINE.id,
        PkCompoundCatalog.RHODIOLA_ROSEA.id,
        PkCompoundCatalog.ASHWAGANDHA.id,
        PkCompoundCatalog.NICOTINE_BUCCAL.id,
    )

    /**
     * Evaluates active compound [windows] deterministically and returns observational overlap notes.
     *
     * Rules (strictly observational, zero medical/prescriptive advice):
     * 1. Active GLP-1/incretin during an oral dose -> gastric emptying timing observation.
     * 2. `>= 2` active stimulants within 6h of [bedtimeEpochSec] -> pre-sleep overlap observation.
     * 3. Active ethanol overlapping any CNS-active compound -> factual label observation.
     */
    fun findOverlaps(
        windows: List<PkActiveCompoundWindow>,
        catalog: List<PkCompoundSpec> = PkCompoundCatalog.ALL,
        bedtimeEpochSec: Long? = null,
    ): List<PkOverlapNote> {
        if (windows.size < 2) return emptyList()

        val specsById = catalog.associateBy { it.id.lowercase(Locale.US) }
        val enriched = windows.map { w -> enrichWindow(w, specsById) }
        val notes = mutableListOf<PkOverlapNote>()

        // 1. GLP-1 active during oral dose (gastric emptying / oral absorption timing)
        val glp1Windows = enriched.filter { isGlp1GastricEmptyingWindow(it, specsById) }
        val oralWindows = enriched.filter { it.route == Route.ORAL }
        if (glp1Windows.isNotEmpty() && oralWindows.isNotEmpty()) {
            val matchedGlp1 = linkedSetOf<String>()
            val matchedOral = linkedSetOf<String>()
            val matchedGlp1Names = linkedSetOf<String>()
            val matchedOralNames = linkedSetOf<String>()
            val citations = linkedSetOf<String>()
            var minOverlapStart = Long.MAX_VALUE
            var maxOverlapEnd = Long.MIN_VALUE

            for (g in glp1Windows) {
                for (o in oralWindows) {
                    if (g.compoundId.equals(o.compoundId, ignoreCase = true)) continue
                    val overlap = overlapInterval(g, o) ?: continue
                    // Oral dose taken during active GLP-1 window or overlapping GLP-1 active phase
                    if (o.takenAtEpochSec in g.activeStartEpochSec..g.activeEndEpochSec ||
                        overlap.second > overlap.first
                    ) {
                        // Bound gastric-emptying overlap to the oral absorption window (~4h post-oral dose), skipping prior-day already-absorbed doses
                        val oralAbsStart = maxOf(overlap.first, o.takenAtEpochSec)
                        val oralAbsEnd = minOf(overlap.second, o.takenAtEpochSec + 4L * 3_600L)
                        if (oralAbsEnd <= oralAbsStart) continue
                        matchedGlp1.add(g.compoundId)
                        matchedOral.add(o.compoundId)
                        matchedGlp1Names.add(shortDisplayName(g.compoundId, g.compoundName))
                        matchedOralNames.add(shortDisplayName(o.compoundId, o.compoundName))
                        if (g.provenanceCitation.isNotBlank()) citations.add(g.provenanceCitation)
                        minOverlapStart = minOf(minOverlapStart, oralAbsStart)
                        maxOverlapEnd = maxOf(maxOverlapEnd, oralAbsEnd)
                    }
                }
            }

            if (matchedGlp1.isNotEmpty() && matchedOral.isNotEmpty()) {
                val ids = (matchedGlp1 + matchedOral).sorted()
                val glpLabel = matchedGlp1Names.joinToString(", ")
                val oralLabel = matchedOralNames.joinToString(", ")
                notes.add(
                    PkOverlapNote(
                        kind = PkOverlapNoteKind.GLP1_ORAL_ABSORPTION_TIMING,
                        compoundIds = ids,
                        overlapStartEpochSec = minOverlapStart,
                        overlapEndEpochSec = maxOverlapEnd,
                        headline = "GLP-1 peak window delays gastric emptying (oral absorption timing)",
                        detail = "$glpLabel active during oral $oralLabel window — FDA label notes delayed gastric emptying can shift oral absorption timing.",
                        citation = citations.firstOrNull().orEmpty().ifBlank {
                            "FDA DailyMed Prescribing Information §12.2, §12.3"
                        },
                    ),
                )
            }
        }

        // 2. >= 2 active stimulants within 6h of bedtime
        if (bedtimeEpochSec != null) {
            val preSleepStart = bedtimeEpochSec - PRE_SLEEP_STIMULANT_WINDOW_SEC
            val stimulantsNearBed = enriched
                .filter { w ->
                    isStimulantWindow(w, specsById) &&
                        w.activeEndEpochSec >= preSleepStart &&
                        w.activeStartEpochSec <= bedtimeEpochSec
                }
                .groupBy { it.compoundId.lowercase(Locale.US) }
                .values
                .map { group ->
                    group.reduce { acc, item ->
                        acc.copy(
                            activeStartEpochSec = minOf(acc.activeStartEpochSec, item.activeStartEpochSec),
                            activeEndEpochSec = maxOf(acc.activeEndEpochSec, item.activeEndEpochSec),
                        )
                    }
                }
                .sortedBy { it.compoundId }

            if (stimulantsNearBed.size >= 2) {
                val overlapStart = stimulantsNearBed.maxOf { maxOf(it.activeStartEpochSec, preSleepStart) }
                val overlapEnd = stimulantsNearBed.minOf { minOf(it.activeEndEpochSec, bedtimeEpochSec) }
                val spanStart = minOf(overlapStart, overlapEnd)
                val spanEnd = maxOf(overlapStart, overlapEnd)
                val names = stimulantsNearBed.map { shortDisplayName(it.compoundId, it.compoundName) }
                val citation = stimulantsNearBed.firstNotNullOfOrNull { it.provenanceCitation.takeIf(String::isNotBlank) }
                    ?: PkCompoundCatalog.CAFFEINE.provenance.citation
                notes.add(
                    PkOverlapNote(
                        kind = PkOverlapNoteKind.MULTIPLE_STIMULANTS_PRE_SLEEP,
                        compoundIds = stimulantsNearBed.map { it.compoundId },
                        overlapStartEpochSec = spanStart,
                        overlapEndEpochSec = spanEnd,
                        headline = "Multiple active stimulants near sleep window",
                        detail = "${names.joinToString(" & ")} both remain active within 6h of bedtime; clinical literature notes elevated sleep latency and reduced slow-wave sleep with late stimulant load.",
                        citation = citation,
                    ),
                )
            }
        }

        // 3. Ethanol + CNS-active compound overlapping window
        val ethanolWindows = enriched.filter { it.compoundId.equals(PkCompoundCatalog.ETHANOL.id, ignoreCase = true) }
        if (ethanolWindows.isNotEmpty()) {
            val cnsOverlaps = linkedMapOf<String, Pair<String, Pair<Long, Long>>>()
            for (eth in ethanolWindows) {
                for (other in enriched) {
                    if (other.compoundId.equals(PkCompoundCatalog.ETHANOL.id, ignoreCase = true)) continue
                    if (!isCnsActiveWindow(other, specsById)) continue
                    val overlap = overlapInterval(eth, other) ?: continue
                    val key = other.compoundId.lowercase(Locale.US)
                    val existing = cnsOverlaps[key]
                    val mergedSpan = if (existing == null) {
                        overlap
                    } else {
                        minOf(existing.second.first, overlap.first) to maxOf(existing.second.second, overlap.second)
                    }
                    cnsOverlaps[key] = shortDisplayName(other.compoundId, other.compoundName) to mergedSpan
                }
            }
            if (cnsOverlaps.isNotEmpty()) {
                val otherIds = cnsOverlaps.keys.sorted()
                val otherNames = otherIds.mapNotNull { cnsOverlaps[it]?.first }
                val spanStart = cnsOverlaps.values.minOf { it.second.first }
                val spanEnd = cnsOverlaps.values.maxOf { it.second.second }
                notes.add(
                    PkOverlapNote(
                        kind = PkOverlapNoteKind.ETHANOL_CNS_ACTIVE_OVERLAP,
                        compoundIds = (listOf(PkCompoundCatalog.ETHANOL.id) + otherIds).distinct().sorted(),
                        overlapStartEpochSec = spanStart,
                        overlapEndEpochSec = spanEnd,
                        headline = "Alcohol active alongside ${otherNames.joinToString(" & ")}",
                        detail = "Active windows overlap for Alcohol and ${otherNames.joinToString(", ")}; clinical reference notes ethanol saturable ADH clearance alters nocturnal RHR, REM, and CNS arousal.",
                        citation = PkCompoundCatalog.ETHANOL.provenance.citation,
                    ),
                )
            }
        }

        return notes.sortedWith(
            compareBy<PkOverlapNote> { it.kind.ordinal }
                .thenBy { it.overlapStartEpochSec }
                .thenBy { it.compoundIds.joinToString(",") },
        )
    }

    /**
     * Convenience entry point computing active windows directly from logged [doses] and solved
     * [curvesByCompoundId] over an evaluation interval.
     */
    fun findOverlapsFromCurves(
        doses: List<DoseEvent>,
        curvesByCompoundId: Map<String, PkCurveResult>,
        catalog: List<PkCompoundSpec> = PkCompoundCatalog.ALL,
        bedtimeEpochSec: Long? = null,
    ): List<PkOverlapNote> {
        val specsById = catalog.associateBy { it.id.lowercase(Locale.US) }
        val windows = mutableListOf<PkActiveCompoundWindow>()

        val dosesByCanonicalId = doses
            .filter { !it.doseUnknown }
            .groupBy { ev ->
                PkCompoundCatalog.findByIdOrAlias(ev.compoundId)?.id
                    ?: DoseWikiCatalogParser.findByIdOrAlias(catalog, ev.compoundId)?.id
                    ?: ev.compoundId.trim().lowercase(Locale.US)
            }

        for ((cid, curve) in curvesByCompoundId) {
            val spec = specsById[cid.lowercase(Locale.US)]
            val compoundDoses = dosesByCanonicalId[cid].orEmpty()
            val latestDose = compoundDoses.maxByOrNull { it.takenAtEpochSec }
            val route = latestDose?.route ?: spec?.defaultRoute ?: Route.ORAL
            val takenAt = latestDose?.takenAtEpochSec ?: 0L
            val name = spec?.name ?: latestDose?.compoundName ?: cid

            val activeSpan: Pair<Long, Long>? = when (curve) {
                is PkCurveResult.SystemicMassCurve -> {
                    val threshold = activeThresholdFor(spec, curve.peakCanonical)
                    val curveStart = curve.points.firstOrNull()?.epochSec ?: 0L
                    val curveEnd = curve.points.lastOrNull()?.epochSec ?: Long.MAX_VALUE
                    val sameDayEarliest = compoundDoses
                        .filter { it.takenAtEpochSec in curveStart..curveEnd }
                        .minOfOrNull { it.takenAtEpochSec }
                    val minEpoch = if (sameDayEarliest != null && (spec?.halfLifeHours ?: 0.0) < 24.0) sameDayEarliest else Long.MIN_VALUE
                    val activePts = curve.points.filter {
                        it.epochSec >= minEpoch && maxOf(it.centralCanonical, it.centralHighCanonical ?: 0.0) >= threshold
                    }
                    if (activePts.isNotEmpty()) {
                        val startSec = if (sameDayEarliest != null && (spec?.halfLifeHours ?: 0.0) < 24.0) {
                            minOf(sameDayEarliest, activePts.first().epochSec)
                        } else activePts.first().epochSec
                        startSec to activePts.last().epochSec
                    } else null
                }
                is PkCurveResult.EthanolBacCurve -> {
                    val activePts = curve.points.filter {
                        maxOf(it.michaelisMentenGdL, it.mmHighGdL ?: 0.0) >= PkEthanolModel.DEFAULT_CLEAR_THRESHOLD_GDL
                    }
                    if (activePts.isNotEmpty()) {
                        activePts.first().epochSec to activePts.last().epochSec
                    } else null
                }
                is PkCurveResult.PhaseEnvelopeCurve -> {
                    val activePts = curve.points.filter {
                        maxOf(it.centralCanonical, it.centralHighCanonical ?: 0.0) >= 0.05
                    }
                    if (activePts.isNotEmpty()) {
                        activePts.first().epochSec to activePts.last().epochSec
                    } else null
                }
                is PkCurveResult.NonKinetic -> {
                    val gi = curve.absorptionWindowHours
                    if (gi != null && takenAt > 0L) {
                        takenAt to (takenAt + (gi.endInclusive * 3_600.0).toLong())
                    } else null
                }
                is PkCurveResult.SaturationTimeline -> null
            }

            if (activeSpan != null && activeSpan.second >= activeSpan.first) {
                windows.add(
                    PkActiveCompoundWindow(
                        compoundId = cid,
                        compoundName = name,
                        route = route,
                        takenAtEpochSec = if (takenAt > 0L) takenAt else activeSpan.first,
                        activeStartEpochSec = activeSpan.first,
                        activeEndEpochSec = activeSpan.second,
                        category = spec?.category ?: PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
                        qualitativeNotes = spec?.qualitativeNotes.orEmpty(),
                        provenanceCitation = spec?.provenance?.citation.orEmpty(),
                        isStimulant = isStimulantSpec(cid, spec),
                        isCnsActive = isCnsActiveSpec(cid, spec),
                    ),
                )
            }
        }

        // Also include oral non-kinetic doses that might not have curves in the map (e.g. Mg/VitD) when GLP-1 is active
        val coveredIds = windows.map { it.compoundId.lowercase(Locale.US) }.toSet()
        for ((cid, group) in dosesByCanonicalId) {
            if (cid.lowercase(Locale.US) in coveredIds) continue
            val spec = specsById[cid.lowercase(Locale.US)]
            val latest = group.maxByOrNull { it.takenAtEpochSec } ?: continue
            if (latest.route == Route.ORAL) {
                windows.add(
                    PkActiveCompoundWindow(
                        compoundId = cid,
                        compoundName = spec?.name ?: latest.compoundName,
                        route = latest.route,
                        takenAtEpochSec = latest.takenAtEpochSec,
                        activeStartEpochSec = latest.takenAtEpochSec,
                        activeEndEpochSec = latest.takenAtEpochSec + 2L * 3_600L,
                        category = spec?.category ?: PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
                        qualitativeNotes = spec?.qualitativeNotes.orEmpty(),
                        provenanceCitation = spec?.provenance?.citation.orEmpty(),
                        isStimulant = isStimulantSpec(cid, spec),
                        isCnsActive = isCnsActiveSpec(cid, spec),
                    ),
                )
            }
        }

        return findOverlaps(windows = windows, catalog = catalog, bedtimeEpochSec = bedtimeEpochSec)
    }

    private fun enrichWindow(
        window: PkActiveCompoundWindow,
        specsById: Map<String, PkCompoundSpec>,
    ): PkActiveCompoundWindow {
        val spec = specsById[window.compoundId.lowercase(Locale.US)] ?: return window
        return window.copy(
            category = spec.category,
            qualitativeNotes = window.qualitativeNotes.ifBlank { spec.qualitativeNotes },
            provenanceCitation = window.provenanceCitation.ifBlank { spec.provenance.citation },
            isStimulant = window.isStimulant || isStimulantSpec(spec.id, spec),
            isCnsActive = window.isCnsActive || isCnsActiveSpec(spec.id, spec),
        )
    }

    private fun isGlp1GastricEmptyingWindow(
        window: PkActiveCompoundWindow,
        specsById: Map<String, PkCompoundSpec>,
    ): Boolean {
        val spec = specsById[window.compoundId.lowercase(Locale.US)]
        return window.category == PkCompoundCategory.GLP1_INCRETIN ||
            spec?.category == PkCompoundCategory.GLP1_INCRETIN ||
            window.qualitativeNotes.contains("gastric emptying", ignoreCase = true)
    }

    private fun isStimulantWindow(
        window: PkActiveCompoundWindow,
        specsById: Map<String, PkCompoundSpec>,
    ): Boolean {
        if (window.isStimulant) return true
        val spec = specsById[window.compoundId.lowercase(Locale.US)]
        return isStimulantSpec(window.compoundId, spec) ||
            window.qualitativeNotes.contains("stimulant", ignoreCase = true) ||
            window.qualitativeNotes.contains("sympathetic stimulator", ignoreCase = true)
    }

    private fun isStimulantSpec(compoundId: String, spec: PkCompoundSpec?): Boolean {
        val idLower = compoundId.lowercase(Locale.US)
        if (idLower in KNOWN_STIMULANT_IDS) return true
        if (spec == null) return false
        return spec.qualitativeNotes.contains("stimulant", ignoreCase = true) ||
            spec.qualitativeNotes.contains("sympathetic stimulator", ignoreCase = true) ||
            spec.qualitativeNotes.contains("eugeroic", ignoreCase = true)
    }

    private fun isCnsActiveWindow(
        window: PkActiveCompoundWindow,
        specsById: Map<String, PkCompoundSpec>,
    ): Boolean {
        if (window.isCnsActive || window.isStimulant) return true
        val spec = specsById[window.compoundId.lowercase(Locale.US)]
        return isCnsActiveSpec(window.compoundId, spec)
    }

    private fun isCnsActiveSpec(compoundId: String, spec: PkCompoundSpec?): Boolean {
        val idLower = compoundId.lowercase(Locale.US)
        if (idLower == PkCompoundCatalog.ETHANOL.id) return false
        if (idLower in KNOWN_CNS_ACTIVE_IDS) return true
        if (spec == null) return false
        if (spec.provenance.sourceTier == PkProvenanceTier.DOSEWIKI_CC0) return true
        return isStimulantSpec(idLower, spec) ||
            spec.qualitativeNotes.contains("sleep", ignoreCase = true) ||
            spec.qualitativeNotes.contains("sedat", ignoreCase = true) ||
            spec.qualitativeNotes.contains("blood-brain barrier", ignoreCase = true)
    }

    private fun activeThresholdFor(spec: PkCompoundSpec?, peakCanonical: Double): Double {
        if (peakCanonical <= 0.0 || !peakCanonical.isFinite()) return Double.MAX_VALUE
        val explicit = spec?.clearanceThresholdCanonical
            ?: spec?.bedtimeCautionCanonicalMg
        return if (explicit != null && explicit > 0.0) {
            minOf(explicit * 0.5, peakCanonical * 0.10).coerceAtLeast(1e-6)
        } else {
            (peakCanonical * 0.08).coerceAtLeast(1e-6)
        }
    }

    private fun overlapInterval(a: PkActiveCompoundWindow, b: PkActiveCompoundWindow): Pair<Long, Long>? {
        val start = maxOf(a.activeStartEpochSec, b.activeStartEpochSec)
        val end = minOf(a.activeEndEpochSec, b.activeEndEpochSec)
        return if (end >= start) start to end else null
    }

    private fun shortDisplayName(compoundId: String, rawName: String): String =
        when (compoundId.lowercase(Locale.US)) {
            PkCompoundCatalog.ETHANOL.id -> "Alcohol"
            PkCompoundCatalog.SEMAGLUTIDE_SC.id -> "Sema SC"
            PkCompoundCatalog.SEMAGLUTIDE_ORAL.id -> "Sema Oral"
            else -> rawName.substringBefore(" (").trim().ifEmpty { rawName }
        }
}
