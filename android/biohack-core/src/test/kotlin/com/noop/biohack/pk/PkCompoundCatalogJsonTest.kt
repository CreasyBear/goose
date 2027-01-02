package com.noop.biohack.pk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File

/**
 * Exit gate for R6-01b-2: `Tools/compounds.json` carries the 20 clinical specs with nothing lost.
 *
 * 1. Generating typed data from the JSON gives specs equal, field by field (data-class equality), to the frozen hand-written
 *    [LegacyPkCompoundCatalog], in the same order.
 * 2. Encoding the legacy specs with [encodeCatalog] (a line-for-line mirror of `BiohackJsonCodec.encodeCustomCompound`'s
 *    keys, key order and org.json number form) reproduces the committed file byte for byte.
 *
 * Regenerate the file after a deliberate catalog edit with `GOOSE_WRITE_COMPOUNDS_JSON=1 ./gradlew :biohack-core:test
 * --tests '*PkCompoundCatalogJsonTest*'`, then `python3 tools/gen_compounds_swift.py --write` for Swift.
 */
class PkCompoundCatalogJsonTest {
    private val catalogFile = File("../../Tools/compounds.json")

    @Test
    fun legacySpecsEncodeToTheCommittedJsonByteForByte() {
        val encoded = encodeCatalog(LegacyPkCompoundCatalog.ALL)
        if (System.getenv("GOOSE_WRITE_COMPOUNDS_JSON") == "1") catalogFile.writeText(encoded, Charsets.UTF_8)
        assertEquals(encoded, catalogFile.readText(Charsets.UTF_8))
    }

    @Test
    fun generatedCatalogEqualsAllTwentyLegacySpecsFieldByField() {
        val legacy = LegacyPkCompoundCatalog.ALL
        val decoded = ClinicalCatalog.ALL
        assertEquals(20, legacy.size)
        assertEquals(legacy.map { it.id }, decoded.map { it.id })
        legacy.zip(decoded).forEach { (old, new) -> assertEquals("spec ${old.id}", old, new) }
        assertEquals(legacy, decoded)
        assertEquals(catalogFile.readText(Charsets.UTF_8), encodeCatalog(decoded))
    }

    @Test
    fun classpathResourceIsTheToolsFile() {
        val bytes = checkNotNull(javaClass.classLoader.getResourceAsStream(ClinicalCatalog.RESOURCE_PATH)).use { it.readBytes() }
        assertEquals(catalogFile.readText(Charsets.UTF_8), bytes.toString(Charsets.UTF_8))
    }

    @Test
    fun namedConstantsResolveToTheLoadedEntries() {
        assertSame(ClinicalCatalog.ALL[0], ClinicalCatalog.CAFFEINE)
        assertSame(ClinicalCatalog.ALL[19], ClinicalCatalog.OMEGA_3)
        val named = listOf(
            ClinicalCatalog.CAFFEINE, ClinicalCatalog.ETHANOL, ClinicalCatalog.ELECTROLYTES_SODIUM,
            ClinicalCatalog.SEMAGLUTIDE_SC, ClinicalCatalog.SEMAGLUTIDE_ORAL, ClinicalCatalog.TIRZEPATIDE_SC,
            ClinicalCatalog.LIRAGLUTIDE_SC, ClinicalCatalog.L_THEANINE, ClinicalCatalog.MAGNESIUM_GLYCINATE,
            ClinicalCatalog.MAGNESIUM_L_THREONATE, ClinicalCatalog.MELATONIN_IR, ClinicalCatalog.MELATONIN_ER,
            ClinicalCatalog.CREATINE_MONOHYDRATE, ClinicalCatalog.ALPHA_GPC, ClinicalCatalog.L_TYROSINE,
            ClinicalCatalog.RHODIOLA_ROSEA, ClinicalCatalog.ASHWAGANDHA, ClinicalCatalog.NICOTINE_BUCCAL,
            ClinicalCatalog.VITAMIN_D3, ClinicalCatalog.OMEGA_3,
        )
        named.zip(ClinicalCatalog.ALL).forEach { (n, a) -> assertSame(a, n) }
    }

    @Test
    fun lookupTrimsAndLowercasesIdsAndAliases() {
        assertSame(ClinicalCatalog.ETHANOL, ClinicalCatalog.findByIdOrAlias("  ALCOHOL "))
        assertSame(ClinicalCatalog.SEMAGLUTIDE_SC, ClinicalCatalog.findByIdOrAlias("Wegovy"))
        assertSame(ClinicalCatalog.OMEGA_3, ClinicalCatalog.findByIdOrAlias("fish_oil"))
        assertNull(ClinicalCatalog.findByIdOrAlias("not_a_compound"))
    }

    // ---- encoder: mirrors BiohackJsonCodec.encodeCustomCompound / encodeKineticModel / encodeTitrationStep ----

    private fun encodeCatalog(specs: List<PkCompoundSpec>): String =
        pretty(linkedMapOf("catalogFormat" to ClinicalCatalog.CATALOG_FORMAT, "compounds" to specs.map(::encodeCompound)), "") + "\n"

    private fun encodeCompound(spec: PkCompoundSpec): Map<String, Any?> = linkedMapOf<String, Any?>().apply {
        put("id", spec.id)
        put("name", spec.name)
        put("category", spec.category.name)
        put("defaultRoute", spec.defaultRoute.name)
        put("defaultFormulation", spec.defaultFormulation.name)
        put("unitFamily", spec.unitFamily.name)
        put("defaultDoseAmount", spec.defaultDose.amount)
        put("defaultDoseUnit", spec.defaultDose.unit.name)
        put("model", encodeModel(spec.model))
        put("provenance", linkedMapOf<String, Any?>().apply {
            put("sourceTier", spec.provenance.sourceTier.name)
            put("citation", spec.provenance.citation)
            spec.provenance.halfLifeRangeHours?.let { put("halfLifeRangeStart", it.start); put("halfLifeRangeEnd", it.endInclusive) }
            spec.provenance.tmaxRangeHours?.let { put("tmaxRangeStart", it.start); put("tmaxRangeEnd", it.endInclusive) }
            put("isProxyKinetic", spec.provenance.isProxyKinetic)
        })
        put("qualitativeNotes", spec.qualitativeNotes)
        put("aliases", spec.aliases.sorted())
        put("titrationCadence", spec.titrationCadence.sortedBy { it.stepIndex }.map { step ->
            linkedMapOf<String, Any?>().apply {
                put("stepIndex", step.stepIndex)
                put("doseAmount", step.doseQuantity.amount)
                put("doseUnit", step.doseQuantity.unit.name)
                put("intervalHours", step.intervalHours)
                put("durationDays", step.durationDays)
                if (step.label.isNotEmpty()) put("label", step.label)
            }
        })
        spec.bedtimeCautionCanonicalMg?.let { put("bedtimeCautionCanonicalMg", it) }
        spec.bedtimeHighRiskCanonicalMg?.let { put("bedtimeHighRiskCanonicalMg", it) }
        spec.clearanceThresholdCanonical?.let { put("clearanceThresholdCanonical", it) }
    }

    private fun encodeModel(model: KineticModel): Map<String, Any?> = linkedMapOf<String, Any?>().apply {
        when (model) {
            is KineticModel.Bateman1Comp -> {
                put("type", "BATEMAN_1COMP")
                put("halfLifeHours", model.halfLifeHours)
                put("timeToPeakHours", model.timeToPeakHours)
                put("bioavailability", model.bioavailability)
                model.fedEffect?.let { fe ->
                    put("fedEffect", linkedMapOf<String, Any?>().apply {
                        put("tmaxMultiplier", fe.tmaxMultiplier)
                        put("lagHours", fe.lagHours)
                        if (fe.note.isNotEmpty()) put("note", fe.note)
                    })
                }
                model.typicalIntervalHours?.let { put("typicalIntervalHours", it) }
            }
            is KineticModel.BimodalRelease -> {
                put("type", "BIMODAL_RELEASE")
                put("halfLifeHours", model.halfLifeHours)
                put("irTimeToPeakHours", model.irTimeToPeakHours)
                put("bioavailability", model.bioavailability)
                put("immediateFraction", model.immediateFraction)
                put("erLagHours", model.erLagHours)
                put("erDurationHours", model.erDurationHours)
            }
            is KineticModel.SaturableEthanol -> {
                put("type", "SATURABLE_ETHANOL")
                put("zeroOrderBetaGdLPerHour", model.zeroOrderBetaGdLPerHour)
                put("holfordVmaxGramsPerHourAt70Kg", model.holfordVmaxGramsPerHourAt70Kg)
                put("michaelisKmGdL", model.michaelisKmGdL)
                put("clearThresholdGdL", model.clearThresholdGdL)
            }
            is KineticModel.TissueSaturation -> {
                put("type", "TISSUE_SATURATION")
                put("maintenanceDaysToSaturation", model.maintenanceDaysToSaturation)
                put("loadingDoseGramsPerDay", model.loadingDoseGramsPerDay)
                put("loadingDaysToSaturation", model.loadingDaysToSaturation)
                put("washoutDays", model.washoutDays)
            }
            is KineticModel.HomeostaticIntake -> {
                put("type", "HOMEOSTATIC_INTAKE")
                model.absorptionWindowHours?.let { put("absorptionWindowStart", it.start); put("absorptionWindowEnd", it.endInclusive) }
                model.linkedTelemetry?.let { put("linkedTelemetry", it) }
                put("refusalReason", model.refusalReason)
            }
            is KineticModel.TissueStore -> {
                put("type", "TISSUE_STORE")
                put("linkedBiomarkerKey", model.linkedBiomarkerKey)
                put("steadyStateWeeksStart", model.steadyStateWeeks.first)
                put("steadyStateWeeksEnd", model.steadyStateWeeks.last)
                put("washoutDays", model.washoutDays)
                put("refusalReason", model.refusalReason)
            }
            is KineticModel.PhaseEnvelope -> error("the clinical catalog holds no PhaseEnvelope")
        }
    }

    /** Two-space indented JSON; numbers in org.json form (`JSONObject.numberToString`: integral doubles drop `.0`). */
    private fun pretty(v: Any?, indent: String): String = when (v) {
        null -> "null"
        is Boolean -> v.toString()
        is Int -> v.toString()
        is Double -> {
            require(v.isFinite())
            val s = v.toString()
            if ('.' in s && 'E' !in s) s.trimEnd('0').trimEnd('.') else s
        }
        is String -> quote(v)
        is List<*> -> if (v.isEmpty()) "[]" else
            v.joinToString(",\n", "[\n", "\n$indent]") { "$indent  " + pretty(it, "$indent  ") }
        is Map<*, *> -> if (v.isEmpty()) "{}" else
            v.entries.joinToString(",\n", "{\n", "\n$indent}") { (k, x) -> "$indent  ${quote(k as String)}: " + pretty(x, "$indent  ") }
        else -> error("unencodable ${v::class}")
    }

    private fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c == '\n' -> append("\\n")
            c == '\t' -> append("\\t")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }
}
