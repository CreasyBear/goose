package com.noop.core

import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.data.AlignedNightsDto
import com.noop.data.DoseUnitCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The route is an injection: it takes a site and can draw from a vial. This is the core's rule (Swift
 * `InjectionSiteRotationAdvisor.requiresRotation`), and an intravenous dose is not one. No op answers it yet, so this is the
 * app's one copy, and every screen asks it.
 */
val Route.takesSite: Boolean get() = this == Route.SUBCUTANEOUS || this == Route.INTRAMUSCULAR

/** Drawn into a syringe, also into a vein (Swift `GooseFormatter.isInjected`). Outside the app nobody can say from which vial. */
val Route.isInjected: Boolean get() = takesSite || this == Route.IV_BOLUS

/** The usual dose, or null when there is none: a compound of the wearer's own is saved with 0 when they gave none. The core will answer this. */
val PkCompoundSpec.usualDose: DoseQuantity? get() = defaultDose.takeIf { it.amount > 0.0 }

/**
 * Dose rules both phones take from the core, each a pure op that opens no store: what an amount becomes in another unit,
 * whether an amount is far above the wearer's usual, and which nights came after a dose.
 */
object CoreDoseRules {
    const val AMOUNT_CHECK = "goose.doseAmountCheck"
    const val UNIT_CHANGE = "goose.doseUnitChange"
    const val NIGHTS = "goose.doseNights"

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    @Serializable
    private data class UnitChangeWire(val amountText: String, val unit: DoseUnitCode)

    /** An amount field and its unit, held as one value. */
    data class DoseEntry(val amountText: String, val unit: DoseUnit) {
        /** The dose typed, or null while the field holds no positive amount. */
        val quantity: DoseQuantity? get() = amountText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let { DoseQuantity(it, unit) }

        /** What it weighs, for a vial's sums. Null for mL and IU. */
        val mg: Double? get() = quantity?.takeIf { it.family == UnitFamily.MASS }?.toCanonical()
    }

    /**
     * [entry] in [toUnit]: the same dose, or blank when it has no value there (mg to mL). Blank too when the core cannot
     * answer, so an amount is never kept under a unit it was not typed in.
     */
    suspend fun changeUnit(entry: DoseEntry, toUnit: DoseUnit): DoseEntry {
        if (entry.unit == toUnit) return entry
        val args = JSONObject().put("amountText", entry.amountText).put("unit", entry.unit.name).put("toUnit", toUnit.name).toString()
        return runCatchingCancellable {
            val raw = withContext(Dispatchers.IO) { answer(UNIT_CHANGE, args) { CoreRuntime.call(UNIT_CHANGE, args) } }
            val changed = json.decodeFromString(UnitChangeWire.serializer(), raw)
            DoseEntry(changed.amountText, DoseUnit.valueOf(changed.unit.name))
        }.getOrElse { DoseEntry("", toUnit) }
    }

    /** [usualAmount] [usualUnit] is what the wearer takes, and the dose is [multiple] times it. Null fields when not large. */
    @Serializable
    data class AmountCheck(
        val isLarge: Boolean,
        val usualAmount: Double? = null,
        val usualUnit: DoseUnitCode? = null,
        val multiple: Double? = null,
    )

    suspend fun checkAmount(
        compoundId: String, quantity: DoseQuantity, recent: List<DoseQuantity>, customCompounds: List<PkCompoundSpec> = emptyList(),
    ): AmountCheck {
        val args = JSONObject().put("compoundId", compoundId).put("amount", quantity.amount).put("unit", quantity.unit.name)
            .put("recent", JSONArray(recent.map { JSONObject().put("amount", it.amount).put("unit", it.unit.name) }))
            .apply { if (customCompounds.isNotEmpty()) put("customCompounds", JSONArray(customCompounds.map { JSONObject(BiohackJsonCodec.encodeCustomCompound(it)) })) }
            .toString()
        val raw = withContext(Dispatchers.IO) { answer(AMOUNT_CHECK, args) { CoreRuntime.call(AMOUNT_CHECK, args) } }
        return json.decodeFromString(AmountCheck.serializer(), raw)
    }

    /** The window's nights by index from its first day: those after a dose, and the rest. */
    @Serializable
    data class NightSplit(val exposed: List<Int>, val unexposed: List<Int>, val leftOut: List<Int>? = null)

    /** [aligned] is the nights either side of a dose. Night 0 is the first sleep that ended after it. */
    @Serializable
    data class DoseNights(val aligned: AlignedNightsDto, val split: NightSplit, val daysNotLoaded: Boolean? = null)

    suspend fun nights(
        compoundId: String, doseEpochsSec: List<Long>, days: List<CoreGooseWire.TrendsInputs.Day>, startDay: LocalDate, dayCount: Int,
        zone: ZoneId,
    ): DoseNights {
        val args = JSONObject().put("compoundId", compoundId).put("doseEpochsSec", JSONArray(doseEpochsSec))
            .put("days", JSONArray(days.map(CoreGooseWire::encode))).put("startDayIso", startDay.toString()).put("dayCount", dayCount)
            .put("zone", CoreGooseWire.encode(CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(doseEpochsSec.maxOrNull() ?: 0L))))
            .toString()
        val raw = withContext(Dispatchers.IO) { answer(NIGHTS, args) { CoreRuntime.call(NIGHTS, args) } }
        return json.decodeFromString(DoseNights.serializer(), raw)
    }

    private fun answer(op: String, args: String, call: () -> String?): String {
        if (!CoreGoose.available) throw CoreGooseException("$op: native core unavailable")
        val seam = CoreGoose.callSeam
        val raw = (if (seam != null) seam(op, args) else call()) ?: throw CoreGooseException("$op: no answer")
        val root = runCatching { JSONObject(raw) }.getOrElse { throw CoreGooseException("$op: answer is not JSON") }
        if (root.has("error")) throw CoreGooseException("$op: ${root.optString("error")}")
        return raw
    }
}
