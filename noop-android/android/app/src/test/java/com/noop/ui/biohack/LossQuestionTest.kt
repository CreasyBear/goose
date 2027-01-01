package com.noop.ui.biohack

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.noop.biohack.BiohackStore
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkPreset
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.ui.capture.PkStackBundleResolver
import com.noop.ui.designsystem.GooseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** SHARED-045: what Goose cannot bring back is asked about first, and only when something would really go. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class LossQuestionTest {
    @get:Rule val compose = createComposeRule()

    private val spec = ClinicalCatalog.TIRZEPATIDE_SC

    @Test
    fun aHalfLifeGoesAtOnce() {
        val deleted = mutableListOf<String>()
        compose.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    HalfLifeOverridePane(
                        ClinicalCatalog.ALL, mapOf(spec.id to PkCompoundOverride(spec.id, 90.0, "", 1L)), spec.id,
                        onSaveOverride = {}, onDeleteOverride = { deleted += it },
                    )
                }
            }
        }
        compose.onNodeWithText("Reset to reference default").performScrollTo().performClick()
        compose.waitForIdle()
        // It can be undone, so nothing asks first.
        compose.onNodeWithText("Delete your half-life for Tirzepatide?").assertDoesNotExist()
        assertEquals(listOf(spec.id), deleted)
    }

    /** Save on an edit asks nothing, unless the new kind hides part of what was there. */
    @Test
    fun anEditAsksOnlyWhenItDropsWhatTheFormNoLongerShows() {
        val steps = List(4) { TitrationStep(it, DoseQuantity(2.5 * (it + 1), DoseUnit.MG), 168.0, 28) }
        fun build(shape: ProgramShape) = checkNotNull(assembleStudioDraft(
            editingSchedule = null, identity = StudioScheduleIdentity("s", "p"),
            selectedDate = LocalDate.of(2026, 1, 1), zone = ZoneOffset.UTC, selectedSpec = spec,
            shape = shape, cadence = StudioCadence.Weekly, startTimeText = "08:00", seedTime = "08:00",
            stepRows = steps.map { EditableTitrationStep.of(it.doseQuantity, it.durationDays) },
            onDaysText = "5", offDaysText = "2", washoutDaysText = "7", activeDaysText = "14",
        ).first)
        val titration = build(ProgramShape.SteppedTitration)
        val cycle = build(ProgramShape.OnOffCycle)
        val trial = build(ProgramShape.NofOneTrial)
        fun ask(saved: DoseSchedule, edited: DoseSchedule) = LossQuestion.scheduleEdit(saved, edited, "Tirzepatide")?.detail
        assertNull(ask(titration, titration.copy(steps = steps.take(3))))
        assertNull(ask(cycle, cycle.copy(cycleOnDays = 6)))
        assertNull(ask(trial, trial))
        assertEquals("Changing this removes steps 2 to 4. Logged doses stay.", ask(titration, cycle))
        assertEquals("Changing this removes steps 2 to 4. Logged doses stay.", ask(titration, trial))
        assertEquals("Changing this removes its 5 days on and 2 days off. Logged doses stay.", ask(cycle, build(ProgramShape.DailyStack)))
        assertEquals("Changing this removes its washouts. Logged doses stay.", ask(trial, titration))
    }

    /** A stack saved under a name already used writes over the amounts of the compounds the two share, and nothing else. */
    @Test
    fun aStackAsksOnlyForTheAmountsItWouldReplace() {
        val store = InMemoryBiohackStore()
        fun dose(compound: com.noop.biohack.pk.PkCompoundSpec, mg: Double) =
            StagedIntakeItem.Dose(compound.id, compound, compound.name, DoseQuantity(mg, DoseUnit.MG))
        val tea = ClinicalCatalog.L_THEANINE
        val cafe = ClinicalCatalog.CAFFEINE
        PkStackBundleResolver.saveCustomStackFromStagedDoses("Focus", listOf(dose(tea, 200.0), dose(cafe, 100.0)), store, 42)
        fun replaced(name: String, vararg doses: StagedIntakeItem.Dose) =
            PkStackBundleResolver.amountsReplaced(name, doses.toList(), store.listStack(), store.listPresets())
        assertEquals(emptyList<String>(), replaced("Focus", dose(tea, 200.0), dose(cafe, 100.0)))
        assertEquals(listOf(formatPkChipLabel(cafe)), replaced("focus", dose(tea, 200.0), dose(cafe, 50.0)))
        assertEquals(emptyList<String>(), replaced("Evening", dose(tea, 100.0), dose(cafe, 50.0)))

        val inStack = store.listPresets().first { it.compoundId.equals(cafe.id, ignoreCase = true) }
        assertEquals("Delete ${formatPkChipLabel(cafe)} from Focus?", LossQuestion.preset(inStack).title)
    }

    /** A compound that comes twice in a stack is two doses, and a save keeps both. Leaving one out is asked about. */
    @Test
    fun aStackKeepsBothDosesOfOneCompound() {
        val cafe = ClinicalCatalog.CAFFEINE
        fun dose(mg: Double) = StagedIntakeItem.Dose("${cafe.id}-$mg", cafe, cafe.name, DoseQuantity(mg, DoseUnit.MG))
        for (name in listOf("Focus", "Morning Stack")) {
            val store = InMemoryBiohackStore()
            fun save(vararg doses: StagedIntakeItem.Dose) = PkStackBundleResolver.saveCustomStackFromStagedDoses(name, doses.toList(), store, 42)
            fun saved() = (store.listPresets().map { it.defaultCountOrDose } + store.listStack().map { it.defaultDoseMg }).sorted()
            fun replaced(vararg doses: StagedIntakeItem.Dose) =
                PkStackBundleResolver.amountsReplaced(name, doses.toList(), store.listStack(), store.listPresets())
            assertEquals(2, save(dose(100.0), dose(50.0)))
            assertEquals(2, save(dose(100.0), dose(50.0)))
            assertEquals(listOf(50.0, 100.0), saved())
            assertEquals(emptyList<String>(), replaced(dose(50.0), dose(100.0)))
            assertEquals(listOf(formatPkChipLabel(cafe)), replaced(dose(100.0)))
            assertEquals(1, save(dose(100.0)))
            assertEquals(listOf(100.0), saved())
        }
    }

    @Test fun aLegacyTimingLabelHasNoSavedRouteToReplace() {
        val name = "Pre-Sleep Stack"
        val spec = ClinicalCatalog.MELATONIN_IR
        val dose = StagedIntakeItem.Dose("one", spec, spec.name, spec.defaultDose, Route.SUBLINGUAL)
        val store = InMemoryBiohackStore()
        PkStackBundleResolver.saveCustomStackFromStagedDoses(name, listOf(dose), store, 42)
        val legacy = store.listStack().single().copy(timingLabel = name)
        fun replaced(item: StagedIntakeItem.Dose) =
            PkStackBundleResolver.amountsReplaced(name, listOf(item), listOf(legacy), emptyList())
        assertEquals(emptyList<String>(), replaced(dose))
        assertEquals(listOf(formatPkChipLabel(spec)), replaced(dose.copy(count = 2)))
        // A legacy row must leave the explicitly recorded route available for its own occurrence.
        val saved = listOf(legacy, store.listStack().single())
        val other = dose.copy(key = "two", route = Route.ORAL)
        assertEquals(emptyList<String>(), PkStackBundleResolver.amountsReplaced(name, listOf(dose, other), saved, emptyList()))
        assertEquals(listOf(formatPkChipLabel(spec)), PkStackBundleResolver.amountsReplaced(name, listOf(dose.copy(route = Route.ORAL), other), saved, emptyList()))
    }

    /** The name says which stack a dose is in. The ids of `A-B` and `A B` start the same, and neither save touches the other's doses. */
    @Test
    fun aStackLeavesTheDosesOfAnotherOneAlone() {
        val store = InMemoryBiohackStore()
        fun save(name: String, vararg doses: StagedIntakeItem.Dose) = PkStackBundleResolver.saveCustomStackFromStagedDoses(name, doses.toList(), store, 42)
        fun saved(name: String) = store.listPresets().filter { PkStackBundleResolver.savedStackItem(it)?.first == name }
            .map { it.compoundId to it.defaultCountOrDose }.toSet()
        save("A-B", caffeine(100.0), caffeine(50.0))
        val second = arrayOf(caffeine(100.0), StagedIntakeItem.Dose("tea", ClinicalCatalog.L_THEANINE, "tea", DoseQuantity(200.0, DoseUnit.MG)))
        assertEquals(emptyList<String>(), PkStackBundleResolver.amountsReplaced("A B", second.toList(), store.listStack(), store.listPresets()))
        save("A B", *second)
        assertEquals(setOf("caffeine" to 100.0, "caffeine" to 50.0), saved("A-B"))
        assertEquals(setOf("caffeine" to 100.0, ClinicalCatalog.L_THEANINE.id to 200.0), saved("A B"))
    }

    /** A save that stops half way has taken no amount, and the same save again ends it. The same doses in another order write nothing. */
    @Test
    fun aStackThatIsSavedInPartHasLostNothing() {
        val kept = InMemoryBiohackStore()
        fun amounts() = kept.listPresets().map { it.defaultCountOrDose }.sorted()
        PkStackBundleResolver.saveCustomStackFromStagedDoses("Focus", listOf(caffeine(100.0), caffeine(50.0)), kept, 42)
        var writesLeft = 0
        val stopping = object : BiohackStore by kept {
            override fun upsertPreset(preset: PkPreset) {
                check(writesLeft-- > 0) { "stopped" }
                kept.upsertPreset(preset)
            }
        }
        PkStackBundleResolver.saveCustomStackFromStagedDoses("Focus", listOf(caffeine(50.0), caffeine(100.0)), stopping, 43)
        assertEquals(listOf(50.0, 100.0), amounts())

        val next = listOf(caffeine(75.0), caffeine(25.0))
        writesLeft = 1
        assertTrue(runCatching { PkStackBundleResolver.saveCustomStackFromStagedDoses("Focus", next, stopping, 44) }.isFailure)
        assertTrue(amounts().containsAll(listOf(50.0, 100.0)))
        PkStackBundleResolver.saveCustomStackFromStagedDoses("Focus", next, kept, 44)
        assertEquals(listOf(25.0, 75.0), amounts())
    }

    /** A stack needs an amount for every dose. Without one nothing of it is written, in a built-in stack or in one with its own name. */
    @Test
    fun aStackWithAnUnknownAmountIsNotSavedInPart() {
        for (name in listOf("Focus", "Morning Stack")) {
            val store = InMemoryBiohackStore()
            val unknown = caffeine(0.0).copy(doseUnknown = true)
            assertTrue(runCatching { PkStackBundleResolver.saveCustomStackFromStagedDoses(name, listOf(caffeine(100.0), unknown), store, 42) }.isFailure)
            assertEquals(0, store.listPresets().size + store.listStack().size)
        }
    }

    private fun caffeine(mg: Double) =
        StagedIntakeItem.Dose("caffeine-$mg", ClinicalCatalog.CAFFEINE, ClinicalCatalog.CAFFEINE.name, DoseQuantity(mg, DoseUnit.MG))
}
