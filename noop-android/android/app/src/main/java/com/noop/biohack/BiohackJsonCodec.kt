package com.noop.biohack

import com.noop.biohack.pk.DoseNoteMood
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedEffectSpec
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.ScheduleStepKind
import com.noop.biohack.pk.StepAdvanceMode
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.pk.UnitFamily
import com.noop.corebridge.TrialJsonCodec
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Pure JSON serializer/deserializer using `org.json` (zero extra Maven dependencies).
 */
object BiohackJsonCodec {

    fun encodeStack(item: StackCompound): String = JSONObject().apply {
        put("id", item.id)
        item.rowId?.let { put("rowId", it) }
        put("name", item.name)
        put("defaultDoseMg", item.defaultDoseMg)
        put("halfLifeHours", item.halfLifeHours)
        put("timingLabel", item.timingLabel)
        put("active", item.active)
    }.toString()

    fun decodeStack(json: String): StackCompound {
        val o = JSONObject(json)
        return StackCompound(
            id = o.getString("id"),
            name = o.getString("name"),
            defaultDoseMg = o.getDouble("defaultDoseMg"),
            halfLifeHours = o.getDouble("halfLifeHours"),
            timingLabel = o.optString("timingLabel", ""),
            active = o.optBoolean("active", true),
            rowId = o.optString("rowId", "").ifBlank { null },
        )
    }

    private inline fun <reified E : Enum<E>> parseEnumOrDefault(raw: String?, default: E): E {
        if (raw.isNullOrBlank()) return default
        return enumValues<E>().firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: default
    }

    internal fun parseRouteOrigin(o: JSONObject): DoseRouteOrigin {
        if (!o.has("route") || o.isNull("route")) return DoseRouteOrigin.Omitted
        val raw = o.optString("route", "")
        if (raw.isBlank()) return DoseRouteOrigin.Omitted
        val trimmed = raw.trim()
        val matched = Route.entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
        return if (matched != null) DoseRouteOrigin.Recorded(matched) else DoseRouteOrigin.Unrecognized(raw)
    }

    private fun parseDoseUnitStrict(raw: String): DoseUnit = TrialJsonCodec.parseDoseUnitStrict(raw)

    private inline fun <reified E : Enum<E>> parseEnumStrict(raw: String, fieldName: String): E {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "$fieldName must not be blank" }
        return enumValues<E>().firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
            ?: throw IllegalArgumentException("Unrecognized $fieldName: '$raw'")
    }

    fun encodeDose(d: DoseEvent): String = JSONObject().apply {
        put("id", d.id)
        put("compoundId", d.compoundId)
        put("compoundName", d.compoundName)
        d.stack?.let { stack ->
            put("doseStack", JSONObject().put("name", stack.recipe.name).put("signature", stack.recipe.signature)
                .put("version", stack.version).put("members", JSONArray(stack.memberIds)))
        }
        put("doseMg", d.doseMg)
        put("takenAtEpochSec", d.takenAtEpochSec)
        put("halfLifeHours", d.halfLifeHours)
        if (d.journalQuantity == null) {
            put("doseAmount", d.doseAmount)
            put("doseUnit", d.doseUnit.name)
            when (val origin = d.routeOrigin) {
                is DoseRouteOrigin.Recorded -> put("route", origin.route.name)
                is DoseRouteOrigin.Unrecognized -> put("route", origin.rawCode)
                DoseRouteOrigin.Omitted -> Unit
            }
            put("formulation", d.formulation.name)
            put("fedState", d.fedState.name)
        } else {
            if (d.doseUnit != DoseUnit.MG) put("doseUnit", d.doseUnit.name)
            when (val origin = d.routeOrigin) {
                is DoseRouteOrigin.Recorded -> put("route", origin.route.name)
                is DoseRouteOrigin.Unrecognized -> put("route", origin.rawCode)
                DoseRouteOrigin.Omitted -> Unit
            }
            if (d.formulation != Formulation.IMMEDIATE_RELEASE) put("formulation", d.formulation.name)
            if (d.fedState != FedState.AUTO) put("fedState", d.fedState.name)
        }
        if (d.scheduleId != null) put("scheduleId", d.scheduleId)
        put("doseUnknown", d.doseUnknown)
        if (d.note.isNotEmpty()) put("note", d.note)
        if (d.overrideHalfLifeHours != null) put("overrideHalfLifeHours", d.overrideHalfLifeHours)
        put("sourceKind", d.sourceKind.name)
        if (d.externalRefId != null) put("externalRefId", d.externalRefId)
        put("userModified", d.userModified)
        d.utcOffsetSeconds?.let { put("utcOffsetSeconds", it) }
        d.journalQuantity?.let { put("journalQuantity", JSONObject().put("amount", it.amount).put("unit", it.unit)) }
        d.injectionSite?.takeIf { it.isNotBlank() }?.let { put("injectionSite", it) }
        d.injectionSiteSource?.takeIf { it.isNotBlank() }?.let { put("injectionSiteSource", it) }
        d.lotId?.takeIf { it.isNotBlank() }?.let { put("lotId", it) }
        d.presetId?.takeIf { it.isNotBlank() }?.let { put("presetId", it) }
        d.programId?.takeIf { it.isNotBlank() }?.let { put("programId", it) }
        d.scheduleStepIndex?.let { put("scheduleStepIndex", it) }
    }.toString()

    fun decodeDose(json: String): DoseEvent {
        val o = JSONObject(json)
        val doseMg = o.getDouble("doseMg")
        val doseAmount = if (o.has("doseAmount") && !o.isNull("doseAmount")) {
            o.getDouble("doseAmount")
        } else {
            doseMg
        }
        val doseUnit = if (o.has("doseUnit") && !o.isNull("doseUnit")) {
            o.getString("doseUnit").let { requireNotNull(DoseUnit.fromCode(it)) { "Unrecognized DoseUnit: '$it'" } }
        } else {
            DoseUnit.MG
        }
        val routeOrigin = parseRouteOrigin(o)
        val route = routeOrigin.recordedRoute ?: Route.ORAL
        val formulation = parseEnumOrDefault(o.optString("formulation", ""), Formulation.IMMEDIATE_RELEASE)
        val fedState = parseEnumOrDefault(o.optString("fedState", ""), FedState.AUTO)
        val scheduleId = if (o.has("scheduleId") && !o.isNull("scheduleId")) {
            o.optString("scheduleId", "").takeIf { it.isNotBlank() }
        } else {
            null
        }
        val doseUnknown = o.optBoolean("doseUnknown", false)
        val note = o.optString("note", "")
        val overrideHalfLifeHours = if (o.has("overrideHalfLifeHours") && !o.isNull("overrideHalfLifeHours")) {
            o.getDouble("overrideHalfLifeHours").takeIf { it.isFinite() && it > 0.0 }
        } else {
            null
        }
        val sourceKind = DoseSourceKind.fromCodeOrDefault(o.optString("sourceKind", ""), DoseSourceKind.MANUAL)
        val externalRefId = if (o.has("externalRefId") && !o.isNull("externalRefId")) {
            o.optString("externalRefId", "").takeIf { it.isNotBlank() }
        } else {
            null
        }
        val userModified = o.optBoolean("userModified", false)
        return DoseEvent(
            id = o.getString("id"),
            compoundId = o.getString("compoundId"),
            compoundName = o.getString("compoundName"),
            doseMg = doseMg,
            takenAtEpochSec = o.getLong("takenAtEpochSec"),
            halfLifeHours = o.getDouble("halfLifeHours"),
            doseAmount = doseAmount,
            doseUnit = doseUnit,
            route = route,
            formulation = formulation,
            fedState = fedState,
            scheduleId = scheduleId,
            doseUnknown = doseUnknown,
            note = note,
            overrideHalfLifeHours = overrideHalfLifeHours,
            sourceKind = sourceKind,
            externalRefId = externalRefId,
            userModified = userModified,
            stack = o.optJSONObject("doseStack")?.let { group ->
                val members = group.getJSONArray("members")
                DoseStack(StackRecipe(group.getString("name"), group.getString("signature")), group.getInt("version"),
                    (0 until members.length()).map(members::getString)).also { require(o.getString("id") in it.memberIds) }
            },
            utcOffsetSeconds = if (o.isNull("utcOffsetSeconds")) null else o.getInt("utcOffsetSeconds"),
            journalQuantity = o.optJSONObject("journalQuantity")?.let { JournalQuantity(it.getString("amount"), it.getString("unit")) },
            injectionSite = if (o.has("injectionSite") && !o.isNull("injectionSite")) o.optString("injectionSite", "").takeIf { it.isNotBlank() } else null,
            injectionSiteSource = if (o.has("injectionSiteSource") && !o.isNull("injectionSiteSource")) o.optString("injectionSiteSource", "").takeIf { it.isNotBlank() } else null,
            lotId = if (o.has("lotId") && !o.isNull("lotId")) o.optString("lotId", "").takeIf { it.isNotBlank() } else null,
            presetId = if (o.has("presetId") && !o.isNull("presetId")) o.optString("presetId", "").takeIf { it.isNotBlank() } else null,
            programId = if (o.has("programId") && !o.isNull("programId")) o.optString("programId", "").takeIf { it.isNotBlank() } else null,
            scheduleStepIndex = if (o.has("scheduleStepIndex") && !o.isNull("scheduleStepIndex")) o.optInt("scheduleStepIndex") else null,
            unreadable = o.optJSONObject("unreadable")?.let { rest ->
                UnreadableDose(rest.optDouble("amount").takeIf { it.isFinite() }, rest.optString("unit").takeIf { it.isNotBlank() })
            },
            routeOriginOverride = routeOrigin.takeUnless { it is DoseRouteOrigin.Recorded },
        )
    }

    fun encodeDoseNote(n: DoseSessionNote): String = JSONObject().apply {
        put("id", n.id)
        put("doseId", n.doseId)
        put("recordedAtEpochSec", n.recordedAtEpochSec)
        n.mood?.let { put("mood", it.name) }
        n.intensity?.let { put("intensity", it) }
        put("tags", JSONArray(n.tags))
        if (n.text.isNotEmpty()) put("text", n.text)
    }.toString()

    fun decodeDoseNote(json: String): DoseSessionNote {
        val o = JSONObject(json)
        val mood = if (o.has("mood") && !o.isNull("mood")) {
            DoseNoteMood.fromCodeOrNull(o.optString("mood", ""))
        } else {
            null
        }
        val intensity = if (o.has("intensity") && !o.isNull("intensity")) {
            o.getInt("intensity").takeIf { it in 1..5 }
        } else {
            null
        }
        val tagsArr = o.optJSONArray("tags")
        val tags = buildList {
            if (tagsArr != null) {
                for (i in 0 until tagsArr.length()) {
                    val v = tagsArr.optString(i, "").trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }
        return DoseSessionNote(
            id = o.getString("id"),
            doseId = o.getString("doseId"),
            recordedAtEpochSec = o.getLong("recordedAtEpochSec"),
            mood = mood,
            intensity = intensity,
            tags = tags,
            text = o.optString("text", ""),
        )
    }

    fun encodeFoodSuppression(s: PkFoodSuppression): String = JSONObject().apply {
        put("externalRefId", s.externalRefId)
        put("reason", s.reason)
        put("suppressedAtEpochSec", s.suppressedAtEpochSec)
    }.toString()

    fun decodeFoodSuppression(json: String): PkFoodSuppression {
        val o = JSONObject(json)
        return PkFoodSuppression(
            externalRefId = o.getString("externalRefId"),
            reason = o.getString("reason"),
            suppressedAtEpochSec = o.getLong("suppressedAtEpochSec"),
        )
    }

    private fun encodeTitrationStep(step: TitrationStep): JSONObject = JSONObject().apply {
        put("stepIndex", step.stepIndex)
        put("doseAmount", step.doseQuantity.amount)
        put("doseUnit", step.doseQuantity.unit.name)
        put("intervalHours", step.intervalHours)
        put("durationDays", step.durationDays)
        if (step.label.isNotEmpty()) put("label", step.label)
        if (step.stepKind != ScheduleStepKind.ACTIVE) put("stepKind", step.stepKind.name)
        step.targetLocalMin?.let { put("targetLocalMin", it) }
    }

    private fun decodeTitrationStep(o: JSONObject): TitrationStep = TitrationStep(
        stepIndex = o.getInt("stepIndex"),
        doseQuantity = DoseQuantity(
            amount = o.getDouble("doseAmount"),
            unit = parseDoseUnitStrict(o.getString("doseUnit")),
        ),
        intervalHours = o.getDouble("intervalHours"),
        durationDays = o.getInt("durationDays"),
        label = o.optString("label", ""),
        stepKind = if (o.has("stepKind") && !o.isNull("stepKind")) {
            parseEnumOrDefault(o.optString("stepKind", ""), ScheduleStepKind.ACTIVE)
        } else {
            ScheduleStepKind.ACTIVE
        },
        targetLocalMin = if (o.has("targetLocalMin") && !o.isNull("targetLocalMin")) o.getInt("targetLocalMin") else null,
    )

    fun encodeSchedule(s: DoseSchedule): String = JSONObject().apply {
        put("id", s.id)
        put("compoundId", s.compoundId)
        put("startEpochSec", s.startEpochSec)
        put("active", s.active)
        put("route", s.route.name)
        put("formulation", s.formulation.name)
        if (s.note.isNotEmpty()) put("note", s.note)
        s.programId?.let { put("programId", it) }
        s.stackRecipeId?.let { put("stackRecipeId", it) }
        s.trialId?.let { put("trialId", it) }
        s.endEpochSec?.let { put(BiohackWireKeys.END_EPOCH, it) }
        s.cycleOnDays?.let { put("cycleOnDays", it) }
        s.cycleOffDays?.let { put("cycleOffDays", it) }
        s.cycleAnchorDayIso?.let { put("cycleAnchorDayIso", it) }
        s.startDayIso?.let { put("startDayIso", it) }
        if (s.stepAdvanceMode != StepAdvanceMode.CALENDAR) put("stepAdvanceMode", s.stepAdvanceMode.name)
        put("steps", JSONArray().apply {
            s.steps.sortedBy { it.stepIndex }.forEach { put(encodeTitrationStep(it)) }
        })
    }.toString()

    fun decodeSchedule(json: String): DoseSchedule {
        val o = JSONObject(json)
        val stepsArr = o.optJSONArray("steps")
        val steps = buildList {
            if (stepsArr != null) {
                for (i in 0 until stepsArr.length()) {
                    add(decodeTitrationStep(stepsArr.getJSONObject(i)))
                }
            }
        }
        return BiohackStoreValidation.validateSchedule(
            DoseSchedule(
                id = o.getString("id"),
                compoundId = o.getString("compoundId"),
                startEpochSec = o.getLong("startEpochSec"),
                active = o.optBoolean("active", true),
                steps = steps,
                route = parseEnumOrDefault(o.optString("route", ""), Route.ORAL),
                formulation = parseEnumOrDefault(o.optString("formulation", ""), Formulation.IMMEDIATE_RELEASE),
                note = o.optString("note", ""),
                programId = o.optNonBlank("programId"),
                stackRecipeId = o.optNonBlank("stackRecipeId"),
                trialId = o.optNonBlank("trialId"),
                endEpochSec = BiohackWireKeys.END_EPOCH.let { k -> if (o.has(k) && !o.isNull(k)) o.getLong(k) else null },
                cycleOnDays = if (o.has("cycleOnDays") && !o.isNull("cycleOnDays")) o.getInt("cycleOnDays") else null,
                cycleOffDays = if (o.has("cycleOffDays") && !o.isNull("cycleOffDays")) o.getInt("cycleOffDays") else null,
                cycleAnchorDayIso = o.optNonBlank("cycleAnchorDayIso"),
                startDayIso = o.optNonBlank("startDayIso"),
                stepAdvanceMode = parseEnumOrDefault(o.optString("stepAdvanceMode", ""), StepAdvanceMode.CALENDAR),
            ),
        )
    }

    private fun JSONObject.optNonBlank(key: String): String? =
        if (has(key) && !isNull(key)) optString(key, "").takeIf { it.isNotBlank() } else null

    fun encodeCompoundOverride(o: PkCompoundOverride): String = JSONObject().apply {
        put("compoundId", o.compoundId.trim().lowercase(Locale.US))
        put("overrideHalfLifeHours", o.overrideHalfLifeHours)
        if (o.note.isNotEmpty()) put("note", o.note)
        put("updatedAtEpochSec", o.updatedAtEpochSec)
    }.toString()

    fun decodeCompoundOverride(json: String): PkCompoundOverride {
        val o = JSONObject(json)
        return BiohackStoreValidation.validateAndNormalizeOverride(
            PkCompoundOverride(
                compoundId = o.getString("compoundId"),
                overrideHalfLifeHours = o.getDouble("overrideHalfLifeHours"),
                note = o.optString("note", ""),
                updatedAtEpochSec = o.optLong("updatedAtEpochSec", 0L),
            ),
        )
    }

    fun encodeCustomCompound(spec: PkCompoundSpec): String = JSONObject().apply {
        put("id", spec.id)
        put("name", spec.name)
        put("category", spec.category.name)
        put("defaultRoute", spec.defaultRoute.name)
        put("defaultFormulation", spec.defaultFormulation.name)
        put("unitFamily", spec.unitFamily.name)
        put("defaultDoseAmount", spec.defaultDose.amount)
        put("defaultDoseUnit", spec.defaultDose.unit.name)
        put("model", encodeKineticModel(spec.model))
        put("provenance", JSONObject().apply {
            put("sourceTier", spec.provenance.sourceTier.name)
            put("citation", spec.provenance.citation)
            spec.provenance.halfLifeRangeHours?.let {
                put("halfLifeRangeStart", it.start)
                put("halfLifeRangeEnd", it.endInclusive)
            }
            spec.provenance.tmaxRangeHours?.let {
                put("tmaxRangeStart", it.start)
                put("tmaxRangeEnd", it.endInclusive)
            }
            put("isProxyKinetic", spec.provenance.isProxyKinetic)
        })
        put("qualitativeNotes", spec.qualitativeNotes)
        put("aliases", JSONArray(spec.aliases.sorted()))
        put("titrationCadence", JSONArray().apply {
            spec.titrationCadence.sortedBy { it.stepIndex }.forEach { put(encodeTitrationStep(it)) }
        })
        spec.bedtimeCautionCanonicalMg?.let { put("bedtimeCautionCanonicalMg", it) }
        spec.bedtimeHighRiskCanonicalMg?.let { put("bedtimeHighRiskCanonicalMg", it) }
        spec.clearanceThresholdCanonical?.let { put("clearanceThresholdCanonical", it) }
        spec.estimateNote?.let { put("estimateNote", it) }
    }.toString()

    fun decodeCustomCompound(json: String): PkCompoundSpec {
        val o = JSONObject(json)
        val provObj = o.getJSONObject("provenance")
        val hlRange = if (provObj.has("halfLifeRangeStart") && provObj.has("halfLifeRangeEnd")) {
            provObj.getDouble("halfLifeRangeStart")..provObj.getDouble("halfLifeRangeEnd")
        } else {
            null
        }
        val tmaxRange = if (provObj.has("tmaxRangeStart") && provObj.has("tmaxRangeEnd")) {
            provObj.getDouble("tmaxRangeStart")..provObj.getDouble("tmaxRangeEnd")
        } else {
            null
        }
        val provenance = PkProvenance(
            sourceTier = parseEnumOrDefault(provObj.optString("sourceTier", ""), PkProvenanceTier.USER_CUSTOM),
            citation = provObj.getString("citation"),
            halfLifeRangeHours = hlRange,
            tmaxRangeHours = tmaxRange,
            isProxyKinetic = provObj.optBoolean("isProxyKinetic", false),
        )
        val aliasesArr = o.optJSONArray("aliases")
        val aliases = buildSet {
            if (aliasesArr != null) {
                for (i in 0 until aliasesArr.length()) {
                    val v = aliasesArr.optString(i, "").trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }
        val cadenceArr = o.optJSONArray("titrationCadence")
        val cadence = buildList {
            if (cadenceArr != null) {
                for (i in 0 until cadenceArr.length()) {
                    add(decodeTitrationStep(cadenceArr.getJSONObject(i)))
                }
            }
        }
        val unit = parseDoseUnitStrict(o.getString("defaultDoseUnit"))
        val unitFamily = if (o.has("unitFamily") && !o.isNull("unitFamily")) {
            parseEnumStrict<UnitFamily>(o.getString("unitFamily"), "unitFamily")
        } else {
            unit.family
        }
        return BiohackStoreValidation.validateCustomCompound(
            PkCompoundSpec(
                id = o.getString("id"),
                name = o.getString("name"),
                category = parseEnumOrDefault(o.optString("category", ""), PkCompoundCategory.CUSTOM),
                defaultRoute = parseEnumOrDefault(o.optString("defaultRoute", ""), Route.ORAL),
                defaultFormulation = parseEnumOrDefault(o.optString("defaultFormulation", ""), Formulation.IMMEDIATE_RELEASE),
                unitFamily = unitFamily,
                defaultDose = DoseQuantity(o.getDouble("defaultDoseAmount"), unit),
                model = decodeKineticModel(o.getJSONObject("model")),
                provenance = provenance,
                qualitativeNotes = o.optString("qualitativeNotes", ""),
                aliases = aliases,
                titrationCadence = cadence,
                bedtimeCautionCanonicalMg = if (o.has("bedtimeCautionCanonicalMg") && !o.isNull("bedtimeCautionCanonicalMg")) {
                    o.getDouble("bedtimeCautionCanonicalMg")
                } else {
                    null
                },
                bedtimeHighRiskCanonicalMg = if (o.has("bedtimeHighRiskCanonicalMg") && !o.isNull("bedtimeHighRiskCanonicalMg")) {
                    o.getDouble("bedtimeHighRiskCanonicalMg")
                } else {
                    null
                },
                clearanceThresholdCanonical = if (o.has("clearanceThresholdCanonical") && !o.isNull("clearanceThresholdCanonical")) {
                    o.getDouble("clearanceThresholdCanonical")
                } else {
                    null
                },
                estimateNote = o.optString("estimateNote", "").ifBlank { null },
            ),
        )
    }

    private fun encodeKineticModel(model: KineticModel): JSONObject = JSONObject().apply {
        when (model) {
            is KineticModel.Bateman1Comp -> {
                put("type", "BATEMAN_1COMP")
                put("halfLifeHours", model.halfLifeHours)
                put("timeToPeakHours", model.timeToPeakHours)
                put("bioavailability", model.bioavailability)
                model.fedEffect?.let { fe ->
                    put("fedEffect", JSONObject().apply {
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
                model.absorptionWindowHours?.let {
                    put("absorptionWindowStart", it.start)
                    put("absorptionWindowEnd", it.endInclusive)
                }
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
            is KineticModel.PhaseEnvelope -> {
                put("type", "PHASE_ENVELOPE")
                put("onsetMinMin", model.onsetMinMin)
                put("onsetMaxMin", model.onsetMaxMin)
                put("comeupMinMin", model.comeupMinMin)
                put("comeupMaxMin", model.comeupMaxMin)
                put("peakMinMin", model.peakMinMin)
                put("peakMaxMin", model.peakMaxMin)
                put("offsetMinMin", model.offsetMinMin)
                put("offsetMaxMin", model.offsetMaxMin)
                put("totalMinMin", model.totalMinMin)
                put("totalMaxMin", model.totalMaxMin)
                put("afterEffectsMinMin", model.afterEffectsMinMin)
                put("afterEffectsMaxMin", model.afterEffectsMaxMin)
            }
        }
    }

    private fun decodeKineticModel(o: JSONObject): KineticModel = when (val type = o.getString("type")) {
        "BATEMAN_1COMP" -> {
            val fedObj = o.optJSONObject("fedEffect")
            val fed = fedObj?.let {
                FedEffectSpec(
                    tmaxMultiplier = it.getDouble("tmaxMultiplier"),
                    lagHours = it.optDouble("lagHours", 0.0),
                    note = it.optString("note", ""),
                )
            }
            val interval = if (o.has("typicalIntervalHours") && !o.isNull("typicalIntervalHours")) {
                o.getDouble("typicalIntervalHours")
            } else {
                null
            }
            KineticModel.Bateman1Comp(
                halfLifeHours = o.getDouble("halfLifeHours"),
                timeToPeakHours = o.getDouble("timeToPeakHours"),
                bioavailability = o.optDouble("bioavailability", 1.0),
                fedEffect = fed,
                typicalIntervalHours = interval,
            )
        }
        "BIMODAL_RELEASE" -> KineticModel.BimodalRelease(
            halfLifeHours = o.getDouble("halfLifeHours"),
            irTimeToPeakHours = o.getDouble("irTimeToPeakHours"),
            bioavailability = o.getDouble("bioavailability"),
            immediateFraction = o.getDouble("immediateFraction"),
            erLagHours = o.getDouble("erLagHours"),
            erDurationHours = o.getDouble("erDurationHours"),
        )
        "SATURABLE_ETHANOL" -> KineticModel.SaturableEthanol(
            zeroOrderBetaGdLPerHour = o.optDouble("zeroOrderBetaGdLPerHour", 0.015),
            holfordVmaxGramsPerHourAt70Kg = o.optDouble("holfordVmaxGramsPerHourAt70Kg", 8.5),
            michaelisKmGdL = o.optDouble("michaelisKmGdL", 0.009),
            clearThresholdGdL = o.optDouble("clearThresholdGdL", 0.005),
        )
        "TISSUE_SATURATION" -> KineticModel.TissueSaturation(
            maintenanceDaysToSaturation = o.getInt("maintenanceDaysToSaturation"),
            loadingDoseGramsPerDay = o.getDouble("loadingDoseGramsPerDay"),
            loadingDaysToSaturation = o.getInt("loadingDaysToSaturation"),
            washoutDays = o.getInt("washoutDays"),
        )
        "HOMEOSTATIC_INTAKE" -> {
            val win = if (o.has("absorptionWindowStart") && o.has("absorptionWindowEnd")) {
                o.getDouble("absorptionWindowStart")..o.getDouble("absorptionWindowEnd")
            } else {
                null
            }
            val linked = if (o.has("linkedTelemetry") && !o.isNull("linkedTelemetry")) {
                o.optString("linkedTelemetry", "").takeIf { it.isNotBlank() }
            } else {
                null
            }
            KineticModel.HomeostaticIntake(
                absorptionWindowHours = win,
                linkedTelemetry = linked,
                refusalReason = o.optString(
                    "refusalReason",
                    "Homeostatically clamped by renal regulation; no acute plasma exponential decay curve.",
                ),
            )
        }
        "TISSUE_STORE" -> KineticModel.TissueStore(
            linkedBiomarkerKey = o.getString("linkedBiomarkerKey"),
            steadyStateWeeks = o.getInt("steadyStateWeeksStart")..o.getInt("steadyStateWeeksEnd"),
            washoutDays = o.getInt("washoutDays"),
            refusalReason = o.optString(
                "refusalReason",
                "Tissue-stored micronutrient; tracked by adherence and serum/RBC biomarker panels rather than acute plasma decay.",
            ),
        )
        "PHASE_ENVELOPE" -> KineticModel.PhaseEnvelope(
            onsetMinMin = o.getDouble("onsetMinMin"),
            onsetMaxMin = o.getDouble("onsetMaxMin"),
            comeupMinMin = o.getDouble("comeupMinMin"),
            comeupMaxMin = o.getDouble("comeupMaxMin"),
            peakMinMin = o.getDouble("peakMinMin"),
            peakMaxMin = o.getDouble("peakMaxMin"),
            offsetMinMin = o.getDouble("offsetMinMin"),
            offsetMaxMin = o.getDouble("offsetMaxMin"),
            totalMinMin = o.getDouble("totalMinMin"),
            totalMaxMin = o.getDouble("totalMaxMin"),
            afterEffectsMinMin = o.optDouble("afterEffectsMinMin", 0.0),
            afterEffectsMaxMin = o.optDouble("afterEffectsMaxMin", 0.0),
        )
        else -> throw IllegalArgumentException("Unsupported KineticModel type: $type")
    }

    fun encodeMetabolic(log: MetabolicDayLog): String = JSONObject().apply {
        put("date", log.date)
        if (log.lastMealEpochSec != null) put("lastMealEpochSec", log.lastMealEpochSec)
        if (log.bedtimeEpochSec != null) put("bedtimeEpochSec", log.bedtimeEpochSec)
        put("alcoholUnits", log.alcoholUnits)
        put("electrolytesMg", log.electrolytesMg)
        if (log.rhrNadirOffsetHours != null) put("rhrNadirOffsetHours", log.rhrNadirOffsetHours)
        put("confounders", JSONArray(log.confounders.map { it.name }))
        if (log.notes.isNotBlank()) put("notes", log.notes)
    }.toString()

    fun decodeMetabolic(json: String): MetabolicDayLog {
        val o = JSONObject(json)
        val confArr = o.optJSONArray("confounders")
        val confounders = buildSet {
            if (confArr != null) {
                for (i in 0 until confArr.length()) {
                    runCatching { ConfounderType.valueOf(confArr.getString(i)) }.getOrNull()?.let(::add)
                }
            }
        }
        return MetabolicDayLog(
            date = o.getString("date"),
            lastMealEpochSec = if (o.has("lastMealEpochSec")) o.getLong("lastMealEpochSec") else null,
            bedtimeEpochSec = if (o.has("bedtimeEpochSec")) o.getLong("bedtimeEpochSec") else null,
            alcoholUnits = o.optDouble("alcoholUnits", 0.0),
            electrolytesMg = o.optDouble("electrolytesMg", 0.0),
            rhrNadirOffsetHours = if (o.has("rhrNadirOffsetHours")) o.getDouble("rhrNadirOffsetHours") else null,
            confounders = confounders,
            notes = o.optString("notes", ""),
        )
    }

    fun encodeBootstrap(r: BlockBootstrapResult): JSONObject = TrialJsonCodec.encodeBootstrap(r)
    fun decodeBootstrap(o: JSONObject): BlockBootstrapResult = TrialJsonCodec.decodeBootstrap(o)
    fun encodeEvidence(e: EvidenceEntry): String = TrialJsonCodec.encodeEvidence(e)
    fun decodeEvidence(json: String): EvidenceEntry = TrialJsonCodec.decodeEvidence(json)
    fun encodeTrial(t: TrialRecord): String = TrialJsonCodec.encodeTrial(t)
    fun decodeTrial(json: String): TrialRecord = TrialJsonCodec.decodeTrial(json)

    fun encodeSailing(s: StoredSailingSession): String = JSONObject().apply {
        val r = s.report
        put("sessionId", r.sessionId)
        put("title", r.title)
        put("startedAtSec", r.startedAtSec)
        put("durationSec", r.durationSec)
        put("avgHr", r.avgHr)
        put("peakHr", r.peakHr)
        put("zoneMinutes", JSONObject().apply { r.zoneMinutes.forEach { (k, v) -> put(k.toString(), v) } })
        put("isometricZ1Z2BasePct", r.isometricZ1Z2BasePct)
        put("anaerobicZ4Z5Pct", r.anaerobicZ4Z5Pct)
        put("tackBursts", JSONArray().apply {
            r.tackBursts.forEach { b ->
                put(JSONObject().apply {
                    put("startSec", b.startSec)
                    put("endSec", b.endSec)
                    put("durationSec", b.durationSec)
                    put("peakHr", b.peakHr)
                    put("avgHr", b.avgHr)
                })
            }
        })
        if (r.peakBurstHr != null) put("peakBurstHr", r.peakBurstHr)
        put("firstWindowBaselineHr", r.firstWindowBaselineHr)
        put("finalWindowBaselineHr", r.finalWindowBaselineHr)
        put("cardiacDriftPct", r.cardiacDriftPct)
        put("driftSeverity", r.driftSeverity.name)
        put("estimatedFluidLossLiters", r.estimatedFluidLossLiters)
        put("estimatedSodiumLossMg", r.estimatedSodiumLossMg)
        put("sessionLoadScore", r.sessionLoadScore)
        if (r.acuteLoad7d != null) put("acuteLoad7d", r.acuteLoad7d)
        if (r.chronicLoad28d != null) put("chronicLoad28d", r.chronicLoad28d)
        if (r.acwr != null) put("acwr", r.acwr)
        put("acwrBand", r.acwrBand.name)
        if (r.distanceNm != null) put("distanceNm", r.distanceNm)
        if (r.avgSpeedKnots != null) put("avgSpeedKnots", r.avgSpeedKnots)
        if (r.maxSpeedKnots != null) put("maxSpeedKnots", r.maxSpeedKnots)
        put("hrProfilePreviewBpm", JSONArray(s.hrProfilePreviewBpm))
    }.toString()

    fun decodeSailing(json: String): StoredSailingSession {
        val o = JSONObject(json)
        val zmObj = o.getJSONObject("zoneMinutes")
        val zoneMinutes = (1..5).associateWith { z -> zmObj.optDouble(z.toString(), 0.0) }
        val burstsArr = o.optJSONArray("tackBursts")
        val bursts = buildList {
            if (burstsArr != null) {
                for (i in 0 until burstsArr.length()) {
                    val b = burstsArr.getJSONObject(i)
                    add(
                        TackBurstEvent(
                            startSec = b.getLong("startSec"),
                            endSec = b.getLong("endSec"),
                            durationSec = b.getLong("durationSec"),
                            peakHr = b.getDouble("peakHr"),
                            avgHr = b.getDouble("avgHr"),
                        ),
                    )
                }
            }
        }
        val previewArr = o.optJSONArray("hrProfilePreviewBpm")
        val preview = buildList {
            if (previewArr != null) {
                for (i in 0 until previewArr.length()) add(previewArr.getDouble(i))
            }
        }
        val report = SailingSessionReport(
            sessionId = o.getString("sessionId"),
            title = o.getString("title"),
            startedAtSec = o.getLong("startedAtSec"),
            durationSec = o.getLong("durationSec"),
            avgHr = o.getDouble("avgHr"),
            peakHr = o.getDouble("peakHr"),
            zoneMinutes = zoneMinutes,
            isometricZ1Z2BasePct = o.getDouble("isometricZ1Z2BasePct"),
            anaerobicZ4Z5Pct = o.getDouble("anaerobicZ4Z5Pct"),
            tackBursts = bursts,
            peakBurstHr = if (o.has("peakBurstHr")) o.getDouble("peakBurstHr") else null,
            firstWindowBaselineHr = o.getDouble("firstWindowBaselineHr"),
            finalWindowBaselineHr = o.getDouble("finalWindowBaselineHr"),
            cardiacDriftPct = o.getDouble("cardiacDriftPct"),
            driftSeverity = CardiacDriftSeverity.valueOf(o.getString("driftSeverity")),
            estimatedFluidLossLiters = o.getDouble("estimatedFluidLossLiters"),
            estimatedSodiumLossMg = o.getDouble("estimatedSodiumLossMg"),
            sessionLoadScore = o.getDouble("sessionLoadScore"),
            acuteLoad7d = if (o.has("acuteLoad7d")) o.getDouble("acuteLoad7d") else null,
            chronicLoad28d = if (o.has("chronicLoad28d")) o.getDouble("chronicLoad28d") else null,
            acwr = if (o.has("acwr")) o.getDouble("acwr") else null,
            acwrBand = AcwrBand.valueOf(o.getString("acwrBand")),
            distanceNm = if (o.has("distanceNm")) o.getDouble("distanceNm") else null,
            avgSpeedKnots = if (o.has("avgSpeedKnots")) o.getDouble("avgSpeedKnots") else null,
            maxSpeedKnots = if (o.has("maxSpeedKnots")) o.getDouble("maxSpeedKnots") else null,
        )
        return StoredSailingSession(report = report, hrProfilePreviewBpm = preview)
    }

    fun encodePanel(p: BiomarkerPanel): String = JSONObject().apply {
        put("panelId", p.panelId)
        put("date", p.date)
        put("labName", p.labName)
        put("readings", JSONArray().apply {
            p.readings.forEach { r ->
                put(JSONObject().apply {
                    put("markerKey", r.markerKey)
                    put("displayName", r.displayName)
                    put("value", r.value)
                    put("unit", r.unit)
                    put("date", r.date)
                    put("labName", r.labName)
                    put("qualifier", r.qualifier)
                })
            }
        })
    }.toString()

    fun decodePanel(json: String): BiomarkerPanel {
        val o = JSONObject(json)
        val arr = o.optJSONArray("readings")
        val readings = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val r = arr.getJSONObject(i)
                    add(
                        BiomarkerReading(
                            markerKey = r.getString("markerKey"),
                            displayName = r.getString("displayName"),
                            value = r.getDouble("value"),
                            unit = r.optString("unit", ""),
                            date = r.getString("date"),
                            labName = r.optString("labName", ""),
                            qualifier = r.optString("qualifier", ""),
                        ),
                    )
                }
            }
        }
        return BiomarkerPanel(
            panelId = o.getString("panelId"),
            date = o.getString("date"),
            labName = o.optString("labName", "Local Lab Panel"),
            readings = readings,
        )
    }

    fun encodePreset(preset: PkPreset): String = JSONObject().apply {
        put("id", preset.id)
        put("compoundId", preset.compoundId)
        put("label", preset.label)
        put("mode", preset.mode.name)
        if (preset.unitStrengthMg != null) put("unitStrengthMg", preset.unitStrengthMg)
        if (preset.vialMg != null) put("vialMg", preset.vialMg)
        if (preset.diluentMl != null) put("diluentMl", preset.diluentMl)
        put("defaultCountOrDose", preset.defaultCountOrDose)
        put("unit", preset.unit.name)
        put("createdAtEpochSec", preset.createdAtEpochSec)
    }.toString()

    fun decodePreset(json: String): PkPreset {
        val o = JSONObject(json)
        return PkPreset(
            id = o.getString("id"),
            compoundId = o.getString("compoundId"),
            label = o.getString("label"),
            mode = PkPresetMode.fromCodeOrDefault(o.optString("mode", null)),
            unitStrengthMg = if (o.has("unitStrengthMg") && !o.isNull("unitStrengthMg")) o.getDouble("unitStrengthMg") else null,
            vialMg = if (o.has("vialMg") && !o.isNull("vialMg")) o.getDouble("vialMg") else null,
            diluentMl = if (o.has("diluentMl") && !o.isNull("diluentMl")) o.getDouble("diluentMl") else null,
            defaultCountOrDose = o.getDouble("defaultCountOrDose"),
            unit = o.optString("unit", "MG").let { requireNotNull(DoseUnit.fromCode(it)) { "Unrecognized DoseUnit: '$it'" } },
            createdAtEpochSec = o.optLong("createdAtEpochSec", 0L),
        )
    }

    /** A manual counter has no lot identity. Only the vial writer can establish a draw strength. */
    fun encodeInventoryWrite(item: PkInventoryItem, spec: PkCompoundSpec?): String {
        val measure = DoseUnit.fromCode(item.unitLabel)
        if (measure != null && spec != null) {
            require(measure.family == spec.unitFamily) {
                "Count ${spec.name} in ${spec.defaultDose.unit.symbol} or doses. For a draw, add the vial and its strength."
            }
        }
        return encodeInventory(item)
    }

    /** Lossless for historical capture receipts, even if the original counter cannot be entered today. */
    fun encodeInventory(item: PkInventoryItem): String = JSONObject().apply {
        put("compoundId", item.compoundId)
        put("unitLabel", item.unitLabel)
        put("remainingAmount", item.remainingAmount)
        put("lowThreshold", item.lowThreshold)
        put("updatedAtEpochSec", item.updatedAtEpochSec)
    }.toString()

    fun decodeInventory(json: String): PkInventoryItem {
        val o = JSONObject(json)
        return PkInventoryItem(
            compoundId = o.getString("compoundId"),
            unitLabel = o.getString("unitLabel"),
            remainingAmount = o.getDouble("remainingAmount"),
            lowThreshold = o.optDouble("lowThreshold", 0.0),
            updatedAtEpochSec = o.optLong("updatedAtEpochSec", 0L),
            note = o.optString("note", "").ifBlank { null },
        )
    }

    // Standalone JSON vault encoding/verification moved exclusively to Swift `BiohackVaultCodec`
    // (`biohack.vaultExport` / `biohack.vaultImport`). Record-level encoders/decoders above remain
    // for typed `CoreBiohackStore` RPC payload serialization.
}
