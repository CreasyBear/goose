package com.noop.notif

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.noop.biohack.dueAnswer
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.TitrationStep
import com.noop.domain.GooseSessionClocks
import com.noop.widget.DoseDueLoop
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.ui.biohack.PkScheduledDoseSuggestion
import com.noop.widget.DoseClock
import com.noop.widget.DoseDueState
import com.noop.widget.DoseLoopPrefs
import com.noop.widget.DoseOffer
import com.noop.widget.DueDose
import com.noop.widget.LowSupply
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone

/**
 * The dose reminder posts once per due slot, every notice carries a name-free public version for the lock screen,
 * Taken needs unlock, names hidden means no name or amount anywhere, and low supply follows what is still low.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, shadows = [com.noop.widget.WidgetLaunchShadow::class])
class DoseDueNotifierTest {
    @get:org.junit.Rule val sessionClock = com.noop.domain.SessionClockRule()
    private lateinit var app: Application
    private lateinit var nm: NotificationManager
    private val zone = ZoneId.of("UTC")
    private val clock = DoseClock(Locale.US, zone)
    private val now = Instant.parse("2027-01-15T09:00:00Z").epochSecond
    private val spec = ClinicalCatalog.MAGNESIUM_GLYCINATE

    // The core sends the phase. At 09:00 the 08:00 dose is already overdue.
    private fun due(scheduleId: String = "s1", compoundId: String = spec.id, name: String = spec.name, onTime: Boolean = false) = DueDose(
        suggestion = PkScheduledDoseSuggestion(
            scheduleId, compoundId, name, 0, "200 mg daily", DoseQuantity(200.0, DoseUnit.MG),
            Route.ORAL, Formulation.IMMEDIATE_RELEASE, 24.0, if (onTime) "Due 09:00" else "Overdue 08:00",
        ),
        spec = spec,
        slotKey = "sched:$scheduleId:2027-01-15",
        dueAtSec = if (onTime) now else now - 3_600,
        phase = if (onTime) CoreBiohack.DueSlotPhase.DUE else CoreBiohack.DueSlotPhase.OVERDUE,
        alreadyLogged = false,
    )

    private fun posted(tag: String = "dose-due"): Notification? = shadowOf(nm).getNotification(tag, 4260)
    private fun Notification.title() = extras.getCharSequence("android.title")?.toString()
    private fun Notification.text() = extras.getCharSequence("android.text")?.toString()

    private fun swipeDismissDue() {
        val active = checkNotNull(posted())
        val dismiss = shadowOf(checkNotNull(active.deleteIntent)).savedIntent
        nm.cancel("dose-due", 4260)
        assertTrue(DoseDueNotifier.dismissed(app, dismiss))
    }

    private val defaultZone = TimeZone.getDefault()

    @After
    fun restore() {
        TimeZone.setDefault(defaultZone)
        CoreBiohack.callSeam = null
    }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        // The notifier formats in the phone's zone; pin it to the fixture's.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        sessionClock.pin(Instant.ofEpochSecond(now))
        nm = app.getSystemService(NotificationManager::class.java)
        DoseLoopPrefs.setHideCompoundNames(app, false)
        DoseLoopPrefs.setNotifiedSlots(app, null)
        DoseLoopPrefs.setReminders(app, true)
        DoseLoopPrefs.setLowAlerted(app, emptySet())
        DoseLoopPrefs.takeReword(app)
    }

    /** Settings says from this whether a reminder will show. A blocked kind looked like an allowed one. */
    @Test
    fun `whether a dose notice reaches the user is asked of the app and of its own channel`() {
        assertEquals("no channel yet, and the first notice makes it", DoseNoticeReach.Reaches, DoseDueNotifier.reach(app))
        nm.createNotificationChannel(NotificationChannel("noop_doses", "Doses", NotificationManager.IMPORTANCE_NONE))
        assertEquals(DoseNoticeReach.KindIsOff, DoseDueNotifier.reach(app))
        shadowOf(nm).setNotificationsEnabled(false)
        assertEquals(DoseNoticeReach.AppIsOff, DoseDueNotifier.reach(app))
    }

    /** What the phone drops was told to nobody, so the dose is still announced once its kind is allowed. */
    @Test
    fun `a notice of a blocked kind is not written down as told`() {
        val state = DoseDueState("2027-01-15", listOf(due()), lowSupply = listOf(LowSupply(spec.id, spec.name)))
        nm.createNotificationChannel(NotificationChannel("noop_doses", "Doses", NotificationManager.IMPORTANCE_NONE))
        DoseDueNotifier.publish(app, state)
        assertNull(DoseLoopPrefs.notifiedSlots(app))
        assertTrue(DoseLoopPrefs.lowAlerted(app).isEmpty())

        nm.getNotificationChannel("noop_doses").importance = NotificationManager.IMPORTANCE_DEFAULT
        DoseDueNotifier.publish(app, state)
        assertNotNull(posted())
        assertNotNull(posted("dose-supply"))
        assertNotNull(DoseLoopPrefs.notifiedSlots(app))
    }

    @Test
    fun `hiding names takes them out of the shade before the due list is read`() {
        val dose = due()
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(dose), lowSupply = listOf(LowSupply(spec.id, dose.name))))
        DoseDueNotifier.hideNamesShown(app)
        for (n in listOf(posted()!!, posted("dose-supply")!!)) {
            assertFalse("${n.title()} ${n.text()}".contains(dose.name, ignoreCase = true))
            assertTrue(n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        }
    }

    /**
     * D24: turning Hide compound names on re-words what is already in the shade on the reconcile the switch requests,
     * over itself and without a second alert; turning it off brings the names back the same way.
     */
    @Test
    fun `changing hide names re-words notices already showing, silently`() {
        val dose = due()
        val state = DoseDueState("2027-01-15", listOf(dose), lowSupply = listOf(LowSupply(spec.id, dose.name)))
        DoseDueNotifier.publish(app, state)
        assertTrue(posted()!!.title()!!.contains(dose.name))

        DoseLoopPrefs.setHideCompoundNames(app, true)
        DoseDueNotifier.publish(app, state)
        val hidden = listOf(posted()!!, posted("dose-supply")!!)
        for (n in hidden) {
            val text = "${n.title()} ${n.text()}"
            assertFalse("names leave the shade at once: $text", text.contains(dose.name, ignoreCase = true) || text.contains("200"))
            assertTrue("the re-word does not alert again", n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        }
        assertEquals("Dose overdue · 08:00", hidden[0].title())

        DoseLoopPrefs.setHideCompoundNames(app, false)
        DoseDueNotifier.publish(app, state)
        assertTrue("showing names again re-words back", posted()!!.title()!!.contains(dose.name))

        swipeDismissDue()
        DoseDueNotifier.publish(app, state)
        assertNull("only the change re-words; a swiped-away slot never nags", posted())
        DoseLoopPrefs.setHideCompoundNames(app, false)
        assertFalse("writing the same value marks nothing", DoseLoopPrefs.takeReword(app))
    }

    @Test
    fun `a single due dose posts once with Taken and Snooze`() {
        val state = DoseDueState("2027-01-15", listOf(due()))
        DoseDueNotifier.publish(app, state)
        val n = posted()!!
        assertEquals(listOf("Taken", "Snooze 15 min"), n.actions.map { it.title.toString() })
        swipeDismissDue()
        DoseDueNotifier.publish(app, state)
        assertNull("an explicitly dismissed slot must not nag", posted())
    }

    /** §3.5: Taken writes a health record, so on a secure lock screen it waits for unlock; Snooze and Undo do not. */
    @Test
    fun `Taken requires unlock and Snooze does not`() {
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(due())))
        val (taken, snooze) = posted()!!.actions.toList()
        assertTrue(taken.isAuthenticationRequired)
        assertFalse(snooze.isAuthenticationRequired)
        // The lock screen's public version carries the same actions.
        assertEquals(listOf("Taken", "Snooze 15 min"), posted()!!.publicVersion.actions.map { it.title.toString() })
    }

    /** A watch or a slow shade can still hold the notice of an earlier dose when the next one is posted. */
    @Test
    fun `the buttons of an earlier notice keep their own dose`() {
        fun slots(n: Notification) = n.actions.map { shadowOf(it.actionIntent).savedIntent.getStringExtra("slotKey") }
        val first = due("s1")
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(first)))
        val earlier = posted()!!
        val next = due("s2")
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(next)))

        assertEquals(listOf(first.slotKey, first.slotKey), slots(earlier))
        assertEquals(listOf(next.slotKey, next.slotKey), slots(posted()!!))
    }

    /** Its Snooze says no dose, and a watch can still hold it when the notice of the next dose is up. */
    @Test
    fun `Snooze on a notice of the version before puts off no other dose`() = runBlocking {
        val next = "sched:s2:2027-01-15"
        val asked = mutableListOf<String>()
        CoreBiohack.callSeam = { op, _ -> asked += op; dueAnswer(listOf(next)) }
        DoseLoopPrefs.setNotifiedSlots(app, next)
        DoseDueNotifier.handle(app, Intent(DoseDueNotifier.ACTION_SNOOZE))
        assertFalse(CoreBiohack.SNOOZE in asked)
    }

    @Test
    fun `the first pass after the update calls back the buttons that every notice shared`() {
        fun shared(flag: Int) = PendingIntent.getBroadcast(
            app, 2, Intent(app, DoseDueActionReceiver::class.java).setAction(DoseDueNotifier.ACTION_SNOOZE),
            PendingIntent.FLAG_IMMUTABLE or flag,
        )
        val state = DoseDueState("2027-01-15", listOf(due()))
        DoseDueNotifier.publish(app, state)
        val before = posted()!!
        assertNotNull(shared(PendingIntent.FLAG_UPDATE_CURRENT))

        DoseDueNotifier.publish(app, state)
        assertNull("the old button is gone", shared(PendingIntent.FLAG_NO_CREATE))
        assertNotSame("the notice that shows it is posted once more", before, posted())
        val again = posted()
        DoseDueNotifier.publish(app, state)
        assertSame("and only once", again, posted())
    }

    /** Below API 31 there is no unlock flag: Taken opens the logger, which the keyguard holds until unlock. */
    @Test
    fun `Taken below API 31 opens the app instead of writing from the lock screen`() {
        val old = DoseDueNotifier.takenAction(app, due(), sdk = 30)
        assertTrue(shadowOf(old.actionIntent).isActivityIntent)
        val current = DoseDueNotifier.takenAction(app, due(), sdk = 34)
        assertTrue(shadowOf(current.actionIntent).isBroadcastIntent)
    }

    @Test
    fun `several due doses open the logger and offer no Taken`() {
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(due(), due("s2", ClinicalCatalog.MELATONIN_IR.id, "Melatonin"))))
        val n = posted()!!
        assertEquals(listOf("Open"), n.actions.map { it.title.toString() })
        assertEquals("2 doses due · since 08:00", n.publicVersion.title())
    }

    /** TODAY-079: a snooze puts off the one dose it was for. Another that falls due meanwhile is announced at its own time. */
    @Test
    fun `a dose that falls due while another is snoozed is announced`() {
        val snoozed = due().copy(snoozedUntilSec = now + 900)
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(snoozed)))
        assertNull("the snoozed dose is quiet", posted())

        val other = due("s2", ClinicalCatalog.MELATONIN_IR.id, "Melatonin", onTime = true)
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(snoozed, other)))
        assertTrue("the other one is named, and it alone", posted()!!.title()!!.startsWith("Melatonin"))

        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(due(), other)))
        assertEquals("its snooze is over, and it is announced again", "2 doses due", posted()!!.title())
    }

    /** The 15 minutes are those of the tap, also when the journal was busy and the core could only be asked later. */
    @Test
    fun `Snooze says its dose and when it was tapped`() = runBlocking(GooseSessionClocks.element(sessionClock)) {
        FakeCoreBiohackSeam.install()
        try {
            val shown = due()
            BiohackStoreProvider.openOrShut(app).upsertSchedule(DoseSchedule(
                id = shown.suggestion.scheduleId, compoundId = spec.id, startEpochSec = shown.dueAtSec - 86_400L,
                steps = listOf(TitrationStep(0, shown.suggestion.quantity, 24.0, 60)),
            ))
            val state = DoseDueLoop.state(app)
            assertEquals(shown.drawn, state.remindersDue.single().drawn)
            DoseDueNotifier.publish(app, state)
            val asked = mutableListOf<org.json.JSONObject>()
            CoreBiohack.callSeam = { op, args ->
                if (op == CoreBiohack.SNOOZE) {
                    asked += org.json.JSONObject(args)
                    """{"isSnoozed":true,"untilEpochSec":${now + 900}}"""
                } else FakeCoreBiohackSeam.dispatch(op, args)
            }
            sessionClock.pin(Instant.ofEpochSecond(now + 20))
            val snooze = shadowOf(posted()!!.actions.last().actionIntent).savedIntent
            DoseDueNotifier.handle(app, snooze, tappedAtSec = now)
            DoseDueNotifier.handle(app, Intent(snooze), tappedAtSec = now + 10)
            assertEquals("a duplicate callback cannot extend a snooze", 1, asked.size)
            assertEquals(due().slotKey, asked.single().getString("slotKey"))
            assertEquals(listOf(now, now + 20), listOf("tappedAtEpochSec", "nowEpochSec").map(asked.single()::getLong))
        } finally {
            FakeCoreBiohackSeam.uninstall()
        }
    }

    @Test fun aChangedDoseReplacesTheButtonsWithoutASecondAlert() {
        val dose = due()
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(dose)))
        val changed = dose.copy(suggestion = dose.suggestion.copy(quantity = DoseQuantity(400.0, DoseUnit.MG)))
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(changed)))
        val updated = posted()!!
        assertEquals(changed.drawn, shadowOf(updated.actions.first().actionIntent).savedIntent.getStringExtra("drawn"))
        assertTrue(updated.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    /** A notice that is still up on a watch says 200 mg. Its Taken must not store the 400 mg that the plan has since. */
    @Test
    fun `the Taken of an earlier notice keeps the amount it showed`() {
        fun drawn(n: Notification) = shadowOf(n.actions.first().actionIntent).savedIntent.getStringExtra("drawn")
        val dose = due()
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(dose)))
        val earlier = posted()!!
        val changed = dose.copy(suggestion = dose.suggestion.copy(quantity = DoseQuantity(400.0, DoseUnit.MG)))
        DoseLoopPrefs.setNotifiedSlots(app, null)
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(changed)))
        assertEquals(listOf(dose.drawn, changed.drawn), listOf(drawn(earlier), drawn(posted()!!)))
        assertFalse(dose.drawn == changed.drawn)
    }

    /** A tap that stores nothing is answered, and the reminder is posted anew. The button of the build before did not say its dose. */
    @Test
    fun `a Taken that stores nothing says so`() = runBlocking {
        CoreBiohack.callSeam = { _, _ -> dueAnswer(emptyList()) }
        DoseDueNotifier.handle(app, Intent(DoseDueNotifier.ACTION_TAKEN))
        val told = posted("dose-logged")!!
        assertEquals("Nothing was logged", told.title())
        assertEquals("This was out of date. Check the dose and try again.", told.text())
        assertTrue(told.timeoutAfter > 0)
    }

    /** Its vial is chosen in the app, and a card that hides its dose cannot say what a tap would store. */
    @Test
    fun `an injection and a hidden dose are opened and never taken from the notice`() {
        fun buttons() = posted()!!.actions.map { it.title.toString() }
        val dose = due()
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(dose.copy(suggestion = dose.suggestion.copy(route = Route.SUBCUTANEOUS)))))
        assertEquals(listOf("Open", "Snooze 15 min"), buttons())

        DoseLoopPrefs.setHideCompoundNames(app, true)
        DoseLoopPrefs.setNotifiedSlots(app, null)
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(dose)))
        assertEquals(listOf("Open", "Snooze 15 min"), buttons())
    }

    /** The lock screen shows a useful line, never "Contents hidden", and never a name or an amount. */
    @Test
    fun `every notice is private with a name-free public version`() {
        val dose = due()
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(dose), lowSupply = listOf(LowSupply(spec.id, dose.name))))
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
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(dose), lowSupply = listOf(LowSupply(spec.id, dose.name))))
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
        val onTime = due(onTime = true)
        assertEquals(DoseNoticeCopy("${onTime.name} · 200 mg", "Due 09:00", "Dose due · 09:00"), doseDueCopy(res, listOf(onTime), false, clock))
        assertEquals("Overdue since 09:00", doseDueCopy(res, listOf(onTime.copy(phase = CoreBiohack.DueSlotPhase.OVERDUE)), false, clock).text)
    }

    @Test
    fun `overdue updates a visible notice quietly without replacing the offer`() {
        val dose = due(onTime = true)
        val current = DoseDueState("2027-01-15", listOf(dose))
        val late = current.copy(due = listOf(dose.copy(phase = CoreBiohack.DueSlotPhase.OVERDUE)))
        DoseDueNotifier.publish(app, current)
        val publication = checkNotNull(DoseLoopPrefs.notifiedSlots(app))
        assertEquals("Due 09:00", posted()!!.text())

        sessionClock.pin(Instant.parse("2027-01-15T09:30:00Z"))
        DoseDueNotifier.publish(app, late)
        val updated = posted()!!
        assertEquals("Overdue since 09:00", updated.text())
        assertEquals("Dose overdue · 09:00", updated.publicVersion.title())
        assertTrue(updated.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(publication, DoseLoopPrefs.notifiedSlots(app))
        assertEquals(publication, shadowOf(updated.actions.first().actionIntent).savedIntent.getStringExtra("publication"))
        DoseDueNotifier.publish(app, late)
        assertSame(updated, posted())
    }

    @Test
    fun `an overdue dose does not bring back a dismissed notice`() {
        val dose = due(onTime = true)
        val state = DoseDueState("2027-01-15", listOf(dose))
        DoseDueNotifier.publish(app, state)
        assertNotNull(posted())
        swipeDismissDue()
        sessionClock.pin(Instant.parse("2027-01-15T09:30:00Z"))
        DoseDueNotifier.publish(app, state.copy(due = listOf(dose.copy(phase = CoreBiohack.DueSlotPhase.OVERDUE))))
        assertNull(posted())
    }

    @Test
    fun `reboot mask and restore clear posted slot suppression and repost still due notice`() {
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 1)
        val dose = due(onTime = true)
        val state = DoseDueState("2027-01-15", listOf(dose))
        DoseDueNotifier.publish(app, state)
        val firstKey = checkNotNull(DoseLoopPrefs.notifiedSlots(app))
        assertEquals("${dose.name} · 200 mg", posted()!!.title())

        // Admitted app-driven mask clears the posted-slot key immediately and next publish re-posts.
        DoseDueNotifier.mask(app)
        assertNull(posted())
        assertNull(DoseLoopPrefs.notifiedSlots(app))
        DoseDueNotifier.publish(app, state)
        val afterMaskKey = checkNotNull(DoseLoopPrefs.notifiedSlots(app))
        assertFalse(firstKey == afterMaskKey)
        assertEquals("${dose.name} · 200 mg", posted()!!.title())

        // Device reboot clears NotificationManager without firing deleteIntent (and advances BOOT_COUNT): next publish re-posts.
        nm.cancelAll()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 2)
        DoseDueNotifier.publish(app, state)
        assertNotNull("a rebooted phone must re-post a still-due dose", posted())
        assertEquals("${dose.name} · 200 mg", posted()!!.title())

        // Explicit user swipe-dismiss suppresses same-generation re-posts, while a restore (new generation) re-posts.
        swipeDismissDue()
        DoseDueNotifier.publish(app, state)
        assertNull("user swipe-dismiss must stay suppressed for the same slot and generation", posted())

        val nextSlot = due("s2", ClinicalCatalog.MELATONIN_IR.id, "Melatonin", onTime = true)
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(dose, nextSlot)))
        assertEquals("2 doses due", posted()!!.title())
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
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", lowSupply = listOf(mg, omega)))
        assertEquals("Magnesium, Omega-3", posted("dose-supply")!!.text())

        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", lowSupply = listOf(omega)))
        val partial = posted("dose-supply")!!
        assertEquals("Omega-3", partial.text())
        assertTrue("a recovery must not alert again", partial.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)

        DoseDueNotifier.publish(app, DoseDueState("2027-01-15"))
        assertNull(posted("dose-supply"))
    }

    /** B8: turning reminders off leaves nothing of this loop in the shade, low supply included. */
    @Test
    fun `clear removes the due, logged and low supply notices`() {
        val dose = due()
        DoseDueNotifier.publish(app, DoseDueState("2027-01-15", listOf(dose), lowSupply = listOf(LowSupply(spec.id, dose.name))))
        assertNotNull(posted())
        assertNotNull(posted("dose-supply"))
        DoseDueNotifier.clear(app)
        assertNull(posted())
        assertNull(posted("dose-supply"))
        assertNull(posted("dose-logged"))
        assertEquals(emptySet<String>(), DoseLoopPrefs.lowAlerted(app))
    }

    @Test
    fun `stale Taken and failed or stale Snooze always post explicit wearer feedback`() = runBlocking(GooseSessionClocks.element(sessionClock)) {
        FakeCoreBiohackSeam.install()
        try {
            val shown = due()
            val store = BiohackStoreProvider.openOrShut(app)
            store.upsertSchedule(
                DoseSchedule(
                    id = shown.suggestion.scheduleId,
                    compoundId = spec.id,
                    startEpochSec = shown.dueAtSec - 86_400L,
                    steps = listOf(TitrationStep(0, shown.suggestion.quantity, 24.0, 60)),
                ),
            )
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))
            val firstNotice = checkNotNull(posted())
            val staleTaken = shadowOf(firstNotice.actions.first().actionIntent).savedIntent
            val staleSnooze = shadowOf(firstNotice.actions.last().actionIntent).savedIntent

            // Re-publish a new notice generation/UUID -> old buttons are now stale and must never drop silently.
            DoseLoopPrefs.setNotifiedSlots(app, null)
            DoseDueNotifier.publish(app, DoseDueLoop.state(app))

            nm.cancel("dose-logged", 4260)
            DoseDueNotifier.handle(app, Intent(staleTaken))
            val takenFeedback = checkNotNull(posted("dose-logged"))
            assertEquals("Nothing was logged", takenFeedback.title())
            assertEquals("This was out of date. Check the dose and try again.", takenFeedback.text())

            nm.cancel("dose-logged", 4260)
            DoseDueNotifier.handle(app, Intent(staleSnooze), tappedAtSec = now)
            val snoozeFeedback = checkNotNull(posted("dose-logged"))
            assertEquals("Reminder not snoozed", snoozeFeedback.title())
            assertEquals("This was out of date. Check the dose and try again.", snoozeFeedback.text())
        } finally {
            FakeCoreBiohackSeam.uninstall()
        }
    }

    @Test
    fun `unexpected failure feedback never reports Nothing was logged for a committed take and arms fallback on wake`() =
        runBlocking(GooseSessionClocks.element(sessionClock)) {
            val shown = due()
            val publication = "${DoseOffer.key(listOf(shown), 0L)}:op-committed-1"
            DoseLoopPrefs.saveReceipt(app, "{}", now * 1_000L, operation = "op-committed-1", generation = 0L)
            val committedTakeIntent = Intent(app, DoseDueActionReceiver::class.java)
                .setAction(DoseDueNotifier.ACTION_TAKEN)
                .setData(Uri.fromParts("dose", publication, null))
                .putExtra("generation", 0L)
                .putExtra("publication", publication)

            nm.cancel("dose-logged", 4260)
            DoseDueNotifier.postUnexpectedFailureFeedback(app, committedTakeIntent)
            assertNull("already-committed take must never post Nothing was logged", posted("dose-logged"))

            val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
            alarms.scheduledAlarms.toList().forEach { app.getSystemService(AlarmManager::class.java).cancel(it.operation) }
            DoseDueNotifier.postUnexpectedFailureFeedback(app, Intent(DoseDueNotifier.ACTION_WAKE))
            val fallback = alarms.scheduledAlarms.single()
            assertTrue(fallback.isAllowWhileIdle)
            assertEquals(now * 1_000L + DoseDueLoop.JOURNAL_IN_USE_RETRY_MS, fallback.triggerAtMs)
        }
}
