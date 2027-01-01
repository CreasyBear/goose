package com.noop.ui.biohack

import android.app.Application
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.core.CoreDoseRules
import com.noop.core.CoreGoose
import com.noop.data.toWeigh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** DOSES-006 outside Log dose: a program, a check-in, the assistant and a trial ask the same question before they save. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LargeAmountTest {
    @After fun tearDown() { CoreGoose.callSeam = null }

    private val sema = ClinicalCatalog.SEMAGLUTIDE_SC

    private fun mg(amount: Double) = DoseQuantity(amount, DoseUnit.MG)

    private fun program(vararg amounts: Double) = checkNotNull(assembleStudioDraft(
        editingSchedule = null, identity = StudioScheduleIdentity("s", "p"),
        selectedDate = LocalDate.of(2026, 3, 10), zone = ZoneOffset.ofHours(8), selectedSpec = sema,
        shape = ProgramShape.SteppedTitration, cadence = StudioCadence.Weekly, startTimeText = "08:00", seedTime = "08:00",
        stepRows = amounts.map { EditableTitrationStep.of(mg(it), 28) },
        onDaysText = "1", offDaysText = "0", washoutDaysText = "7", activeDaysText = "14",
    ).first)

    /** The core as it answers: large from 20 mg, and no answer at all for a compound with no usual dose. */
    private fun coreAnswers() {
        CoreGoose.callSeam = { op, args ->
            if (op != CoreDoseRules.AMOUNT_CHECK) null
            else if (JSONObject(args).getDouble("amount") < 20.0) """{"isLarge":false}"""
            else """{"isLarge":true,"usualAmount":1,"usualUnit":"MG","multiple":20}"""
        }
    }

    @Test fun aProgramIsNotSavedBeforeItsLargeStepIsAnswered() = runBlocking {
        coreAnswers()
        val question = AmountQuestion(CoroutineScope(Dispatchers.Unconfined)) { emptyList() }
        var saves = 0
        val typed = typedAmounts(program(1.1, 25.0), saved = null, spec = sema)
        question.beforeSaving(typed) { saves++ }
        withTimeout(10_000) { while (question.large.isEmpty()) delay(5) }
        assertEquals("nothing is saved while it asks", 0, saves)
        assertEquals(listOf(mg(25.0)), question.large.map { it.typed })
        assertTrue(question.large.single().compound.endsWith("Step 2"))
        question.change()
        assertEquals("changing it saves nothing", 0, saves)

        question.beforeSaving(typed) { saves++ }
        withTimeout(10_000) { while (question.large.isEmpty()) delay(5) }
        question.saveAnyway()
        assertEquals("it is asked about, never refused", 1, saves)

        question.beforeSaving(listOf(CaffeineDoseProposal(1, 10.0, 0L, "Caffeine")).toWeigh()) { saves++ }
        withTimeout(10_000) { while (saves == 1) delay(5) }
        assertTrue("an ordinary amount is saved with no question", question.large.isEmpty())
    }

    /** A core that cannot answer holds nothing back. */
    @Test fun noAnswerIsNoQuestion() = runBlocking {
        CoreGoose.callSeam = { _, _ -> null }
        val question = AmountQuestion(CoroutineScope(Dispatchers.Unconfined)) { emptyList() }
        var saves = 0
        question.beforeSaving(listOf(WeighedDose(sema, mg(500.0)))) { saves++ }
        withTimeout(10_000) { while (saves == 0) delay(5) }
        assertTrue(question.large.isEmpty())
    }

    /** What was typed is weighed: not a step already saved, nor the library's own titration. */
    @Test fun onlyTypedStepsAreWeighed() {
        val saved = program(1.1, 25.0)
        assertEquals(listOf(mg(30.0)), typedAmounts(program(1.1, 25.0, 30.0), saved, sema).map { it.quantity })
        val library = sema.titrationCadence.map { it.doseQuantity.amount }.toDoubleArray()
        assertTrue(typedAmounts(program(*library), null, sema).isEmpty())
    }

    @Test fun aCheckInWeighsEachDoseWhole() {
        assertEquals(listOf(mg(800.0)), listOf(CaffeineDoseProposal(8, 100.0, 0L, "Coffee")).toWeigh().map { it.quantity })
    }
}
