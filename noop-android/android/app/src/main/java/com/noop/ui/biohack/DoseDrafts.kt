package com.noop.ui.biohack

import com.noop.biohack.SaidRefusal
import com.noop.biohack.BiohackStore
import com.noop.biohack.JournalQuantity
import com.noop.biohack.StackRecipe
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import com.noop.domain.GooseSessionClocks
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * One tray dose as the core's preview, refusal check and save all take it. The three must be handed the same draft, or the
 * save's hash does not match its preview. [programId] is the due dose's program; a dose that is not due has none.
 */
internal fun StagedIntakeItem.Dose.toDraft(
    whenDraft: CoreBiohack.DoseWhenDraftWire,
    zoneId: String,
    programId: String?,
): CoreBiohack.DoseDraftWire = CoreBiohack.DoseDraftWire(
    requestId = occurrenceId,
    compoundId = compoundSpec.id,
    compoundName = enteredName ?: compoundSpec.name,
    // An amount in the user's own words goes beside the draft, which then records none.
    amount = if (doseUnknown || journalQuantity != null) {
        CoreBiohack.DoseAmountDraftWire.Unrecorded
    } else {
        CoreBiohack.DoseAmountDraftWire.Known(totalQuantity.amount, totalQuantity.unit.name)
    },
    route = route.name,
    formulation = formulation.name,
    fedState = fedState.name,
    site = injectionSite?.takeIf { it.isNotBlank() }?.let { CoreBiohack.SiteDecisionWire.Confirmed(it, injectionSiteSource ?: "userPicked") }
        ?: CoreBiohack.SiteDecisionWire.NotRecorded,
    lot = lotId?.takeIf { it.isNotBlank() }?.let { CoreBiohack.LotDecisionWire.Confirmed(it, presetId) }
        ?: CoreBiohack.LotDecisionWire.NotRecorded,
    whenDraft = whenDraft,
    slot = scheduleId?.let { schedule ->
        scheduleSlotKey?.let { key ->
            // Progress counts a step's doses by this number, so it is the one the core offered the slot with.
            CoreBiohack.DoseSlotRefWire(schedule, key, programId.orEmpty(), requireNotNull(scheduleStepIndex) { "A due dose needs its step." })
        }
    },
    note = note,
    overrideHalfLifeHours = overrideHalfLifeHours,
    zoneId = zoneId,
)

/** The save was sent before and undone since. A form that keeps its id then needs a new one. */
internal class StackUndone : SaidRefusal("This dose was removed.")

/** One dose of a tap: its draft, and what `biohack.commitDoseStack` takes besides ([CoreBiohack.StackDraftWire]). */
internal data class StackDose(
    val draft: CoreBiohack.DoseDraftWire,
    val doseId: String? = null,
    val journalQuantity: JournalQuantity? = null,
    val group: StackRecipe? = null,
    val presetId: String? = null,
)

/**
 * Stores every one of [doses] or none, in one `biohack.commitDoseStack`. Sent again with the same [requestId] and doses it
 * stores nothing and answers `REPLAYED`. Each draft is previewed first for the hash the save checks it by; the preview's own
 * verdict is left to the save, which judges against the vials and the journal. Blocks on the store.
 */
internal suspend fun BiohackStore.saveAsStack(
    doses: List<StackDose>,
    requestId: String,
    zone: ZoneId,
): CoreBiohack.CommitDoseStackResponse {
    val tapMs = GooseSessionClocks.current().nowMs()
    val zoneRecord = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochMilli(tapMs))
    val previewed = doses.map { dose ->
        val hash = CoreGoose.doseCommitPreview(dose.draft, nowMs = tapMs, zone = zoneRecord, zoneId = zone.id).draftHash
        CoreBiohack.StackDraftWire(dose.draft, hash, dose.doseId, dose.journalQuantity, dose.group, dose.presetId)
    }
    val answer = commitDoseStack(previewed, requestId, tapMs)
    if (answer.status == "UNDONE") throw StackUndone()
    return answer
}

/**
 * The first thing the core would refuse if [drafts] were saved now, in the sheet's words, or null when it would take them
 * all. The reasons about the time are left to the time's own line. [vialName] gives a vial's name by its id, where known.
 */
internal fun refusedBeforeSave(
    answer: CoreBiohack.StackShortfallsResponse,
    drafts: List<CoreBiohack.DoseDraftWire>,
    vialName: (String) -> String?,
): String? {
    fun words(reason: String, index: Int?, lotId: String?, lotLabel: String?): String? {
        val draft = index?.let(drafts::getOrNull)
        val compound = draft?.let { formatConsumerCompoundName(it.compoundId, it.compoundName) } ?: "this dose"
        val vial = lotId?.let { vialName(it) ?: lotLabel?.ifBlank { null } ?: "The vial" }
        return doseBlockerProblem(listOf(reason), compound, vial)
    }
    return answer.refusals.firstNotNullOfOrNull { words(it.reason, it.doseIndex, it.lotId, it.lotLabel) }
        ?: answer.shortfalls.firstNotNullOfOrNull { words("lotTooSmall", it.index, it.lotId, it.lotLabel) }
}

/**
 * The one id of a tray's save. It comes from the ids its doses were given when they were put in the tray, so the same tray
 * sent twice is one save, also after the app died, and a tray that was changed is another.
 */
internal fun stackRequestId(doses: List<StagedIntakeItem.Dose>): String =
    "tray_" + UUID.nameUUIDFromBytes(doses.joinToString("|") { it.occurrenceId }.toByteArray(Charsets.UTF_8))
