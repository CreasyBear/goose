package com.noop.notif

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.Route
import com.noop.analytics.ClockFormatPreference
import com.noop.ui.ClockPrefs
import com.noop.ui.biohack.PkScheduledDoseSuggestion
import com.noop.widget.DoseClock
import com.noop.widget.DoseDueState
import com.noop.widget.DoseLoopPrefs
import com.noop.widget.DueDose
import com.noop.widget.LowSupply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone

/**
 * The dose reminder posts once per due slot, every notice carries a name-free public version for the lock screen,
 * Taken needs unlock, names hidden means no name or amount anywhere, and low supply follows what is still low.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DoseDueNotifierTest {
    private lateinit var app: Application
    private lateinit var nm: NotificationManager
    private val zone = ZoneId.of("UTC")
    private val clock = DoseClock(is24 = true, Locale.US, zone)
    // 2027-01-15 09:00 UTC; the dose was due at 08:00.
    private val now = 1_800_003_600L - 1_800_003_600L % 86_400L + 9 * 3_600L
    private val spec = PkCompoundCatalog.MAGNESIUM_GLYCINATE

    private fun due(scheduleId: String = "s1", compoundId: String = spec.id, name: String = spec.name, dueAtSec: Long = now - 3_600) = DueDose(
        suggestion = PkScheduledDoseSuggestion(
            scheduleId, compoundId, name, 0, "200 mg daily", DoseQuantity(200.0, DoseUnit.MG),
            Route.ORAL, Formulation.IMMEDIATE_RELEASE, 24.0, "Overdue 08:00",
        ),
        spec = spec,
        slotKey = "sched:$scheduleId:2027-01-15",
        dueAtSec = dueAtSec,
        alreadyLogged = false,
    )

    private fun posted(tag: String = "dose-due"): Notification? = shadowOf(nm).getNotification(tag, 4260)
    private fun Notification.title() = extras.getCharSequence("android.title")?.toString()
    private fun Notification.text() = extras.getCharSequence("android.text")?.toString()

    private val defaultZone = TimeZone.getDefault()

    @After
    fun restoreZone() = TimeZone.setDefault(defaultZone)

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        // The notifier formats in the phone's zone and the reader's clock; pin both to the fixture's.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        ClockPrefs.setPreference(app, ClockFormatPreference.TWENTY_FOUR_HOUR)
        nm = app.getSystemService(NotificationManager::class.java)
        DoseLoopPrefs.setHideCompoundNames(app, false)
        DoseLoopPrefs.setNotifiedSlots(app, null)
        DoseLoopPrefs.setSnoozeUntilSec(app, 0L)
        DoseLoopPrefs.setLowAlerted(app, emptySet())
        DoseLoopPrefs.takeReword(app)
    }

    /**
     * D24: turning Hide compound names on re-words what is already in the shade on the reconcile the switch requests,
     * over itself and without a second alert; turning it off brings the names back the same way.
     */
    @Test
    fun `changing hide names re-words notices already showing, silently`() {
        val dose = due()
        val state = DoseDueState("2027-01-15", listOf(dose), lowSupply = listOf(LowSupply(spec.id, dose.name)))
        DoseDueNotifier.publish(app, state, now)
        assertTrue(posted()!!.title()!!.contains(dose.name))

        DoseLoopPrefs.setHideCompoundNames(app, true)
        DoseDueNotifier.publish(app, state, now)
        val hidden = listOf(posted()!!, posted("dose-supply")!!)
        for (n in hidden) {
            val text = "${n.title()} ${n.text()}"
            assertFalse("names leave the shade at once: $text", text.contains(dose.name, ignoreCase = true) || text.contains("200"))
            assertTrue("the re-word does not alert again", n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        }
        assertEquals("Dose overdue · 08:00", hidden[0].title())

        DoseLoopPrefs.setHideCompoundNames(app, false)
        DoseDueNotifier.publish(app, state, now)
        assertTrue("showing names again re-words back", posted()!!.title()!!.contains(dose.name))

        nm.cancelAll()
        DoseDueNotifier.publish(app, state, now)
        assertNull("only the change re-words; the same slot still never nags", posted())
        DoseLoopPrefs.setHideCompoundNames(app, false)
        assertFalse("writing the same value marks nothing", DoseLoopPrefs.takeReword(app))
    }

    @Test
    fun `a single due dose posts once with Taken and Snooze`() {
        val state = DoseDueState("2027-01-15", listOf(due()))
        DoseDueNotifier.publish(app, state, now)
        val n = posted()!!
        assertEquals(listOf("Taken", "Snooze 15 min"), n.actions.map { it.title.toString() })
        nm.cancelAll()
        DoseDueNotifier.publish(app, state, now)
        assertNull("the same slot must not nag", posted())
    }

    /** §3.5: Taken writes a health record, so on a secure lock screen it waits for unlock; Snooze and Undo do not. */
    @Test
    fun `Taken requires unlock and Snooze does not`() {
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(due())), now)
        val (taken, snooze) = posted()!!.actions.toList()
        assertTrue(taken.isAuthenticationRequired)
        assertFalse(snooze.isAuthenticationRequired)
        // The lock screen's public version carries the same actions.
        assertEquals(listOf("Taken", "Snooze 15 min"), posted()!!.publicVersion.actions.map { it.title.toString() })
    }

    /** Below API 31 there is no unlock flag: Taken opens the logger, which the keyguard holds until unlock. */
    @Test
    fun `Taken below API 31 opens the app instead of writing from the lock screen`() {
        val old = DoseDueNotifier.takenAction(app, due(), "2027-01-15", sdk = 30)
        assertTrue(shadowOf(old.actionIntent).isActivityIntent)
        val current = DoseDueNotifier.takenAction(app, due(), "2027-01-15", sdk = 34)
        assertTrue(shadowOf(current.actionIntent).isBroadcastIntent)
    }

    @Test
    fun `several due doses open the logger and offer no Taken`() {
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(due(), due("s2", PkCompoundCatalog.MELATONIN_IR.id, "Melatonin"))), now)
        val n = posted()!!
        assertEquals(listOf("Open"), n.actions.map { it.title.toString() })
        assertEquals("2 doses due · since 08:00", n.publicVersion.title())
    }

    @Test
    fun `a snoozed reminder stays quiet until the snooze ends`() {
        val state = DoseDueState("2027-01-15", listOf(due()))
        DoseLoopPrefs.setSnoozeUntilSec(app, now + 900)
        DoseDueNotifier.publish(app, state, now)
        assertNull(posted())
        DoseDueNotifier.publish(app, state, now + 900)
        assertNotNull(posted())
    }

    /** The lock screen shows a useful line, never "Contents hidden", and never a name or an amount. */
    @Test
    fun `every notice is private with a name-free public version`() {
        val dose = due()
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(dose), lowSupply = listOf(LowSupply(spec.id, dose.name))), now)
        for (n in listOf(posted()!!, posted("dose-supply")!!)) {
            assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
            val public = n.publicVersion!!
            val words = "${public.title()} ${public.text()}"
            assertFalse(words, words.contains(dose.name, ignoreCase = true))
            assertFalse(words, words.contains("200"))
        }
        assertEquals("Dose overdue · 08:00", posted()!!.publicVersion.title())
        assertEquals("1 running low", posted("dose-supply")!!.publicVersion.title())
        // Names shown: the shade names the dose and its amount.
        assertEquals("${dose.name} · 200 mg", posted()!!.title())
        assertEquals("Overdue since 08:00", posted()!!.text())
    }

    @Test
    fun `hidden names keep compounds and amounts off the shade too`() {
        DoseLoopPrefs.setHideCompoundNames(app, true)
        val dose = due()
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(dose), lowSupply = listOf(LowSupply(spec.id, dose.name))), now)
        for (n in listOf(posted()!!, posted("dose-supply")!!)) {
            val text = "${n.title()} ${n.text()}"
            assertFalse(text, text.contains(dose.name, ignoreCase = true))
            assertFalse(text, text.contains("200"))
        }
        assertEquals("Dose overdue · 08:00", posted()!!.title())
        assertEquals("1 running low", posted("dose-supply")!!.title())
    }

    @Test
    fun `a dose on time says due, and overdue only after it has waited`() {
        val res = app.resources
        val onTime = due(dueAtSec = now)
        assertEquals(DoseNoticeCopy("${onTime.name} · 200 mg", "Due 09:00", "Dose due · 09:00"), doseDueCopy(res, listOf(onTime), false, now, clock))
        assertEquals("Overdue since 09:00", doseDueCopy(res, listOf(onTime), false, now + DueDose.OVERDUE_AFTER_SEC, clock).text)
        assertEquals("Dose due · 9:00\u00A0AM", doseDueCopy(res, listOf(onTime), true, now, DoseClock(false, Locale.US, zone)).title)
    }

    @Test
    fun `the logged notice names an absolute undo deadline`() {
        assertEquals(
            DoseNoticeCopy("Dose logged", "Undo until 09:17", "Dose logged · Undo until 09:17"),
            doseLoggedCopy(app.resources, now + 17 * 60, clock),
        )
    }

    /** B-R2-2: a partial recovery re-posts what is still low, silently; none left removes it. */
    @Test
    fun `low supply follows what is still low and goes when none is`() {
        val mg = LowSupply(spec.id, "Magnesium")
        val omega = LowSupply("omega_3", "Omega-3")
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", lowSupply = listOf(mg, omega)), now)
        assertEquals("Magnesium, Omega-3", posted("dose-supply")!!.text())

        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", lowSupply = listOf(omega)), now)
        val partial = posted("dose-supply")!!
        assertEquals("Omega-3", partial.text())
        assertTrue("a recovery must not alert again", partial.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)

        DoseDueNotifier.publish(app, DoseDueState("2027-01-15"), now)
        assertNull(posted("dose-supply"))
    }

    /** B8: turning reminders off leaves nothing of this loop in the shade, low supply included. */
    @Test
    fun `clear removes the due, logged and low supply notices`() {
        val dose = due()
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(dose), lowSupply = listOf(LowSupply(spec.id, dose.name))), now)
        assertNotNull(posted())
        assertNotNull(posted("dose-supply"))
        DoseDueNotifier.clear(app)
        assertNull(posted())
        assertNull(posted("dose-supply"))
        assertNull(posted("dose-logged"))
        assertEquals(emptySet<String>(), DoseLoopPrefs.lowAlerted(app))
    }
}
