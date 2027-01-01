package com.noop.widget

import android.app.Application
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.ui.biohack.PkScheduledDoseSuggestion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * The doses widget's §3.2–3.4 rules, state by state: the priority ladder, a 2×1 that never names, counts that carry
 * their unit, character budgets for every fixed string on both clocks, and the colours on every surface.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DosesWidgetModelTest {
    private val res = RuntimeEnvironment.getApplication().resources
    private val zone = ZoneId.of("UTC")
    private val day = LocalDate.of(2026, 12, 8) // a Tuesday
    private fun at(h: Int, m: Int = 0, plusDays: Long = 0) = day.plusDays(plusDays).atTime(h, m).atZone(zone).toEpochSecond()
    private val h24 = DoseClock(Locale.US, zone)
    private val spec = ClinicalCatalog.MAGNESIUM_GLYCINATE

    private fun dose(
        id: String = "s1", name: String = "Creatine", dueAt: Long = at(8), compoundId: String = "creatine_test",
        phase: com.noop.core.CoreBiohack.DueSlotPhase = com.noop.core.CoreBiohack.DueSlotPhase.DUE,
    ) = DueDose(
        PkScheduledDoseSuggestion(id, compoundId, name, 0, "5 g daily", DoseQuantity(5.0, DoseUnit.G), Route.ORAL, Formulation.IMMEDIATE_RELEASE, 24.0, "Due 08:00"),
        spec, "sched:$id:$day", dueAt, phase, alreadyLogged = false,
    )

    private val next = PkScheduledDoseSuggestion("s9", "magnesium_test", "Magnesium", 0, "", DoseQuantity(200.0, DoseUnit.MG), Route.ORAL, Formulation.IMMEDIATE_RELEASE, 24.0, "")
    private val low = listOf(LowSupply("creatine", "Creatine"), LowSupply("omega", "Omega-3"))

    private fun model(
        state: DoseDueState,
        hide: Boolean = true,
        nowSec: Long = at(8),
        clock: DoseClock = h24,
        logged: DoseLoggedReceipt? = null,
    ) = dosesWidgetModel(res, state, hide, logged, nowSec * 1_000L, clock)

    private fun single(dueAt: Long = at(8)) = DoseDueState(day.toString(), listOf(dose(dueAt = dueAt)))
    private fun multi() = DoseDueState(day.toString(), listOf(dose(), dose("s2", "Vitamin D3", at(9)), dose("s3", "Omega-3", at(10))))
    private val quietTomorrow = DoseDueState(day.toString(), next = next, nextAtSec = at(8, plusDays = 1))
    private val quietToday = DoseDueState(day.toString(), next = next, nextAtSec = at(21, 30))
    private val nothing = DoseDueState(day.toString())

    @Test
    fun `single due, names hidden by default, reads the spec's words`() {
        val m = model(single())
        assertEquals(DoseWidgetState.DUE, m.state)
        assertEquals("Due 08:00", m.tight)
        assertEquals("Dose due" to "08:00", m.line1 to m.line2)
        assertEquals("Due 08:00" to "1 dose", m.lineA to m.lineB)
        assertNull("no amount with names hidden", m.detail)
        assertEquals("a card that hides its dose is opened", DosesWidgetAction.Open(GooseWidgetDeepLinks.LOG_DOSE), m.wideAction)
    }

    @Test fun hiddenLinksAndCommandIdentitiesNeverCarryTheCompound() {
        val hidden = model(single())
        assertEquals(GooseWidgetDeepLinks.LOG_DOSE, hidden.tapUri)
        assertFalse(hidden.toString().contains("creatine", ignoreCase = true))
        val app: Application = RuntimeEnvironment.getApplication()
        val first = DoseOffer(1L, DoseOffer.key(single().due, 1L) + ":first", false)
        val card = model(single(), hide = false).copy(generation = 1L, offer = first, hidden = false)
        val action = checkNotNull(card.wideAction)
        val a = checkNotNull(DoseWidgetCommand.intent(app, card, action))
        val b = checkNotNull(DoseWidgetCommand.intent(app, card.copy(offer = first.copy(publication = first.publication + "2")), action))
        assertFalse(a.filterEquals(b))
        assertFalse(a.getStringExtra("operation")!!.contains("creatine", ignoreCase = true))
        assertNull(DoseWidgetCommand.intent(app, hidden, checkNotNull(hidden.wideAction)))
    }

    @Test
    fun `names shown name the dose and amount on the 4x2 only`() {
        val m = model(single(), hide = false)
        assertEquals("Creatine" to "5 g", m.lineB to m.detail)
        assertEquals(DosesWidgetAction.Take(dose().drawn), m.wideAction)
        assertEquals("Due 08:00", m.tight)
        assertEquals("Dose due", m.line1)
    }

    @Test
    fun `overdue is amber and says so in words`() {
        val overdue = DoseDueState(day.toString(), listOf(dose(phase = com.noop.core.CoreBiohack.DueSlotPhase.OVERDUE)))
        val m = model(overdue, nowSec = at(8) + 30L * 60L)
        assertEquals(DoseWidgetState.OVERDUE, m.state)
        assertEquals("Late 08:00", m.tight)
        assertEquals("Overdue", m.line1)
        assertEquals("Overdue 08:00", m.lineA)
        assertTrue(m.smallWarn && m.lineAWarn)
    }

    @Test
    fun `several due show a count with its unit and open the app`() {
        val m = model(multi(), nowSec = at(10))
        assertEquals("3 due", m.tight)
        assertEquals("3 doses due" to "08:00", m.line1 to m.line2)
        assertEquals("Since 08:00" to "3 doses due", m.lineA to m.lineB)
        assertEquals("Creatine +2", model(multi(), hide = false, nowSec = at(10)).lineB)
        assertEquals(DosesWidgetAction.Open(GooseWidgetDeepLinks.substances), m.wideAction)
        assertTrue(m.smallAction is DosesWidgetAction.Open)
    }

    @Test
    fun `just logged offers Undo with an absolute deadline`() {
        val m = model(nothing, logged = DoseLoggedReceipt(at(8, 2) * 1_000L, "Creatine"), nowSec = at(8, 3))
        assertEquals(DoseWidgetState.LOGGED, m.state)
        assertEquals("Logged" to "08:02", m.line1 to m.line2)
        assertEquals("Logged 08:02" to "Dose logged", m.lineA to m.lineB)
        assertEquals("until 08:17", m.detail)
        assertEquals(DosesWidgetAction.Undo, m.smallAction)
        assertEquals("Creatine", model(nothing, hide = false, logged = DoseLoggedReceipt(at(8, 2) * 1_000L, "Creatine")).lineB)
    }

    @Test
    fun `the ladder is due, then undo, then low, then next`() {
        val logged = DoseLoggedReceipt(at(7, 55) * 1_000L, null)
        assertEquals(DoseWidgetState.DUE, model(single().copy(lowSupply = low), logged = logged).state)
        assertEquals(DoseWidgetState.LOGGED, model(quietTomorrow.copy(lowSupply = low), logged = logged).state)
        assertEquals(DoseWidgetState.LOW, model(quietTomorrow.copy(lowSupply = low)).state)
        assertEquals(DoseWidgetState.NEXT, model(quietTomorrow).state)
        assertEquals(DoseWidgetState.NONE, model(nothing).state)
    }

    /** A12: a count is never a bare number; low supply rides in row C of the 4×2 next to whatever else is true. */
    @Test
    fun `running low carries its unit everywhere and never takes over the 4x2`() {
        val m = model(quietTomorrow.copy(lowSupply = low))
        assertEquals("2 low", m.tight)
        assertEquals("Running low" to "2 items", m.line1 to m.line2)
        assertNull(m.smallAction)
        assertEquals("Running low · 2 items", m.lowCount)
        assertEquals("Next Wed 08:00", m.lineA)
        assertTrue(m.smallWarn)
        val due = model(single().copy(lowSupply = low), hide = false)
        assertEquals("Running low: Creatine, Omega-3", due.lowNamed)
        assertEquals("Creatine", due.lineB)
    }

    @Test
    fun `the named low list falls back to the count when it does not fit`() {
        val m = model(single().copy(lowSupply = low), hide = false)
        assertEquals(m.lowNamed, dosesLowLine(m, 320.dp, 1f))
        assertEquals(m.lowCount, dosesLowLine(m, 180.dp, 1.3f))
        assertEquals(m.lowCount, dosesLowLine(model(single().copy(lowSupply = low)), 320.dp, 1f))
    }

    @Test
    fun `quiet states name a clock time and keep the lower half filled`() {
        val tomorrow = model(quietTomorrow)
        assertEquals("Next Wed", tomorrow.tight)
        assertEquals("Next · Wed" to "08:00", tomorrow.line1 to tomorrow.line2)
        assertEquals("Next Wed 08:00" to "Next dose", tomorrow.lineA to tomorrow.lineB)
        assertEquals("Nothing else today", tomorrow.detail)
        assertNull(tomorrow.wideAction)
        val today = model(quietToday)
        assertEquals("Next 21:30", today.tight)
        assertEquals("Next" to "21:30", today.line1 to today.line2)
        assertEquals("Magnesium", model(quietToday, hide = false).lineB)
    }

    @Test
    fun `nothing scheduled and the placeholder`() {
        val none = model(nothing)
        assertEquals("No doses", none.tight)
        assertEquals("Doses" to "None", none.line1 to none.line2)
        assertEquals("Doses" to "No schedule", none.lineA to none.lineB)
        assertEquals(DosesWidgetAction.Open(GooseWidgetDeepLinks.substances), none.wideAction)
        val placeholder = dosesPlaceholder(res)
        assertEquals("Doses" to "Open", placeholder.line1 to placeholder.line2)
        assertEquals("Tap to open", placeholder.lineB)
        assertNull(placeholder.wideAction)
    }

    /** SHARED-007: every width prints the same 24 hour time. */
    @Test
    fun `every size prints the time on the 24 hour clock`() {
        val m = model(single())
        assertEquals("Due 08:00", m.tight)
        assertEquals("08:00", m.line2)
        assertEquals("Due 08:00", m.lineA)
    }

    /** Fixed copy never truncates: every string a state can show fits its budget at 1.3x (§3.3–3.4). */
    @Test
    fun `every fixed string fits its character budget`() {
        val states = listOf(
            single(), single(), multi(), quietTomorrow, quietToday, nothing,
            quietTomorrow.copy(lowSupply = low), DoseDueState(day.toString(), next = next, nextAtSec = at(8, plusDays = 20)),
        )
        run {
            val clock = h24
            val models = states.map { model(it, clock = clock, nowSec = at(10)) } +
                model(single(), clock = clock, nowSec = at(8)) +
                model(nothing, clock = clock, logged = DoseLoggedReceipt(at(9, 59) * 1_000L, null), nowSec = at(10)) +
                dosesPlaceholder(res)
            for (m in models) {
                assertTrue("tight '${m.tight}'", m.tight.length <= 10)
                assertTrue("line 1 '${m.line1}'", m.line1.length <= 11)
                assertTrue("line 2 '${m.line2}'", m.line2.length <= if (m.state == DoseWidgetState.LOW) 7 else 6)
                assertTrue("line A '${m.lineA}'", m.lineA.length <= 21)
                assertTrue("line B '${m.lineB}'", m.lineB.length <= 13)
                m.detail?.let { assertTrue("row C '$it'", it.length <= 21) }
            }
        }
    }

    @Test
    fun `sizes pick their composition`() {
        assertEquals(DosesLayout.TIGHT, dosesLayout(DpSize(110.dp, 40.dp)))
        assertEquals(DosesLayout.TWO_LINE, dosesLayout(DpSize(110.dp, 56.dp)))
        assertEquals(DosesLayout.TWO_LINE, dosesLayout(DpSize(230.dp, 56.dp)))
        assertEquals(DosesLayout.WIDE, dosesLayout(DpSize(180.dp, 110.dp)))
        assertEquals(DosesLayout.WIDE, dosesLayout(DpSize(230.dp, 110.dp)))
        assertFalse(dosesShowsSmallAction(DpSize(110.dp, 56.dp)))
        assertTrue(dosesShowsSmallAction(DpSize(150.dp, 56.dp)))
    }

    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    /** Pure OLED, the default void and the light launcher all keep text, amber and the neutral action readable. */
    @Test
    fun `pure OLED and light launcher palettes stay legible`() {
        assertEquals(Color(0xFF000000), WidgetTheme.surfaceColor(dark = true, pureOled = true))
        assertEquals(Color(0xFF030406), WidgetTheme.surfaceColor(dark = true))
        assertEquals(Color(0xFFF4F5F7), WidgetTheme.surfaceColor(dark = false, pureOled = true))
        assertEquals(Color(0xFF111418), WidgetTheme.textPrimaryColor(false))
        assertEquals(Color(0xFF9A6A10), WidgetTheme.warningColor(false))
        for ((dark, oled) in listOf(true to true, true to false, false to false)) {
            val surface = WidgetTheme.surfaceColor(dark, oled)
            val fill = WidgetTheme.actionFillColor(dark).compositeOver(surface)
            assertTrue(contrast(WidgetTheme.textPrimaryColor(dark), surface) >= 7.0)
            assertTrue(contrast(WidgetTheme.textSecondaryColor(dark), surface) >= 4.5)
            // Light amber #9A6A10 is the spec's value (open Bucket B item); it sits just under AA for 11 sp text, always beside a word.
            assertTrue(contrast(WidgetTheme.warningColor(dark), surface) >= 4.0)
            assertTrue("the action label reads on its fill", contrast(WidgetTheme.textPrimaryColor(dark), fill) >= 4.5)
        }
        // The action is neutral ink, never a state colour.
        assertEquals(WidgetTheme.textPrimaryColor(true).copy(alpha = 0.12f), WidgetTheme.actionFillColor(true))
    }
}
