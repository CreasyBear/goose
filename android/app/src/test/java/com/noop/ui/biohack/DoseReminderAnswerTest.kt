package com.noop.ui.biohack

import android.Manifest
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.core.ProgramEditorWireRequest
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.decodeProgramProjection
import com.noop.widget.DoseLoopPrefs
import java.time.LocalDate
import java.time.ZoneOffset
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * B2, never ambush: reminders stay off until the wearer answers once on their first schedule; the answer is stored
 * either way, and only a yes on Android 13+ asks for the notification permission.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DoseReminderAnswerTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun unanswered() {
        app.getSharedPreferences("noop_dose_loop", 0).edit().clear().commit()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test
    fun `unset means off and unasked`() {
        assertNull(DoseLoopPrefs.remindersAnswer(app))
        assertFalse(DoseLoopPrefs.reminders(app))
        assertTrue("names hidden is the default", DoseLoopPrefs.hideCompoundNames(app))
    }

    @Test
    fun `a no is stored and asks for nothing`() {
        assertFalse(saveDoseReminderAnswer(app, remind = false))
        assertEquals(false, DoseLoopPrefs.remindersAnswer(app))
    }

    @Test
    fun `a yes is stored and asks for the permission only on Android 13 and up`() {
        assertTrue(saveDoseReminderAnswer(app, remind = true, sdk = 33))
        assertEquals(true, DoseLoopPrefs.remindersAnswer(app))
        assertFalse(saveDoseReminderAnswer(app, remind = true, sdk = 32))
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse("already granted", saveDoseReminderAnswer(app, remind = true, sdk = 34))
    }

    /** The pref key keeps its R5-04 name so existing installs keep their choice; only the accessor was renamed. */
    @Test
    fun `hide compound names keeps its stored key`() {
        app.getSharedPreferences("noop_dose_loop", 0).edit().putBoolean("hideNamesOnLockScreen", false).commit()
        assertFalse(DoseLoopPrefs.hideCompoundNames(app))
    }

}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProgramEditorReminderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun restoredPausedScheduleKeepsItsOwnIdentityUnitRouteAndEditedAmount() {
        val spec = ClinicalCatalog.CAFFEINE
        val day = LocalDate.of(2026, 12, 22)
        val original = DoseSchedule(
            id = "paused", compoundId = spec.id, programId = "p", active = false,
            startEpochSec = studioStart(day, 480, ZoneOffset.UTC), startDayIso = day.toString(),
            steps = listOf(TitrationStep(0, DoseQuantity(100.0, DoseUnit.MCG), 48.0, 8, targetLocalMin = 480)),
            route = Route.BUCCAL,
        )
        val restoration = StateRestorationTester(rule)
        var dirty = false
        restoration.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ProgramEditorHost(day, ZoneOffset.UTC, listOf(spec), spec.id, emptySet(), {}, {},
                        editingSchedule = original, onEdited = { dirty = it })
                }
            }
        }
        fun amount() = rule.onNodeWithContentDescription("Step 1 · µg")
        amount().performScrollTo().performTextReplacement("112.5001")
        restoration.emulateSavedInstanceStateRestore()
        amount().performScrollTo().assertTextEquals("112.5001")
        rule.onNodeWithText("Every 2 days at 08:00").assertExists()
        rule.onNodeWithText(Route.BUCCAL.label).assertExists()
        rule.onNodeWithText("Save changes").assertExists()
        rule.runOnIdle { assertTrue(dirty) }
        val step = EditableTitrationStep.of(DoseQuantity(112.5001, DoseUnit.MCG), 8)
        val draft = requireNotNull(assembleStudioDraft(
            original, resolveStudioScheduleIdentity(original, spec.id), day, ZoneOffset.UTC, spec,
            ProgramShape.DailyStack, StudioCadence.EveryTwoDays, "08:00", "08:00", listOf(step), "5", "2", "7", "14",
        ).first)
        assertEquals(original.id, draft.id)
        assertEquals(original.programId, draft.programId)
        assertFalse(draft.active)
        assertEquals(original.route, draft.route)
        assertEquals(step.dose.quantity, draft.steps.single().doseQuantity)
        assertEquals(48.0, draft.steps.single().intervalHours, 0.0)
    }

    @Test
    fun invalidDurationCannotAnswerRemindersAndRetryKeepsTheSameDraft() {
        val app = rule.activity.application
        app.getSharedPreferences("noop_dose_loop", 0).edit().clear().commit()
        val spec = ClinicalCatalog.CAFFEINE
        val writes = mutableListOf<DoseSchedule>()
        val answers = mutableListOf<Boolean>()
        var failures by mutableStateOf(0)
        rule.setContent {
            GooseTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ProgramEditorHost(LocalDate.of(2026, 12, 22), ZoneOffset.UTC, listOf(spec), spec.id, emptySet(),
                        onAnswerReminders = {
                            answers.add(it)
                            saveDoseReminderAnswer(app, it)
                        },
                        onSaveSchedule = { writes.add(it) }, failures = failures)
                }
            }
        }
        fun days(value: String) = rule.onNodeWithContentDescription("Days").performScrollTo().performTextReplacement(value)
        fun save() = rule.onNodeWithText("Save schedule draft").performScrollTo().performClick()
        days("0")
        save()
        rule.runOnIdle { assertTrue(writes.isEmpty() && answers.isEmpty()) }
        days("14")
        rule.onNodeWithText(app.getString(com.noop.R.string.doses_s_remind_first)).performScrollTo().performClick()
        save()
        rule.runOnIdle {
            assertEquals(1, writes.size)
            failures++
        }
        save()
        rule.runOnIdle {
            assertEquals(listOf(false), answers)
            assertEquals(2, writes.size)
            assertEquals(writes.first(), writes.last())
            assertEquals(14, writes.last().steps.single().durationDays)
        }
    }

    @Test
    fun firstSaveAnswersOnceBeforeWritingAndTheLauncherSurvivesLeavingTheForm() {
        val app = rule.activity.application
        app.getSharedPreferences("noop_dose_loop", 0).edit().clear().commit()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val events = mutableListOf<String>()
        var visible by mutableStateOf(true)
        val spec = ClinicalCatalog.CAFFEINE
        rule.setContent {
            GooseTheme {
                val answer = rememberDoseReminderAnswer()
                if (visible) Column(Modifier.verticalScroll(rememberScrollState())) {
                    ProgramEditorHost(
                        LocalDate.of(2026, 12, 22), ZoneOffset.UTC, listOf(spec), spec.id, emptySet(),
                        onAnswerReminders = { events.add("answer $it"); answer(it) },
                        onSaveSchedule = {
                            events.add("saved ${it.compoundId} ${DoseLoopPrefs.remindersAnswer(app)}")
                            visible = false
                        },
                    )
                }
            }
        }
        fun save() {
            rule.onNodeWithText("Save schedule draft").performScrollTo().performClick()
            rule.waitForIdle()
        }
        save()
        assertEquals(listOf("answer true", "saved ${spec.id} true"), events)
        rule.runOnIdle { visible = true }
        rule.onNodeWithText(app.getString(com.noop.R.string.doses_s_remind_first)).assertDoesNotExist()
        save()
        assertEquals(listOf("answer true", "saved ${spec.id} true", "saved ${spec.id} true"), events)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ProgramProjectionTest {
    @Test
    fun listAndDetailUseOnlyTheReportedStepDateAndRejectStaleEdits() {
        val request = ProgramEditorWireRequest("journal", 1797705000, "UTC", 0, 2, "edit", "s")
        val root = JSONObject("""
            {"revision":2,"nowEpochSec":1797705000,"zone":{"offsetSec":0},"start":"edit","scheduleId":"s",
             "lossQuestion":"Discard changes to this program?",
             "programs":[{"id":"p","title":"Coffee","isProgram":true,"stands":"running","startedDayIso":"2026-12-01",
             "doses":[{"scheduleId":"s","compoundId":"caffeine","compoundName":"Caffeine","amount":100,"unit":"MG","route":"ORAL"}],
             "howOften":{"intervalHours":24},"timesMinutes":[480],
             "taken28":{"taken":6,"due":8,"fromDay":"2026-12-01","toDay":"2026-12-22"},
             "takenSoFar":{"taken":6,"due":8,"fromDay":"2026-12-01","toDay":"2026-12-22"},"missedDays":0,
             "steps":[{"number":1,"amount":100,"unit":"MG","doses":8,"logged":6,"isNow":true},
                      {"number":2,"amount":150,"unit":"MG","doses":8,"logged":0,"isNow":false}],
             "stepState":"onTime","nextStepDayIso":"2026-12-25","trialParts":[]}],
             "schedules":[{"id":"s","compoundId":"caffeine","programId":"p","active":false,"startEpochSec":1797705000,
             "steps":[{"stepIndex":0,"amount":112.5,"unit":"MCG","intervalHours":24,"durationDays":8}]}]}
        """)
        fun read() = decodeProgramProjection(root.toString(), request)
        fun words() = ProgramWords(read().programs.single(), ZoneOffset.UTC, LocalDate.of(2026, 12, 22)).state.orEmpty()
        assertEquals(false, read().schedules.single().active)
        assertEquals("MCG", read().schedules.single().steps.single().unit.name)
        val program = root.getJSONArray("programs").getJSONObject(0)
        val initial = words()
        assertTrue(initial.contains("2 more doses, from "))
        program.put("nextStepDayIso", "2026-12-29")
        assertTrue(words() != initial)
        program.remove("nextStepDayIso")
        assertEquals(initial.substringBefore(", from "), words())
        program.put("stepState", "missed").put("stepStateDayIso", "2026-12-21").put("nextStepDayIso", "2026-12-25")
        assertTrue(words().contains("was missed"))
        assertEquals("2026-12-21", read().programs.single().stepStateDayIso)
        program.put("stepState", "skipped")
        assertTrue(words().contains("A skipped dose does not count"))
        assertThrows(IllegalArgumentException::class.java) { decodeProgramProjection(root.toString(), request.copy(revision = 3)) }
        assertThrows(IllegalArgumentException::class.java) { decodeProgramProjection(root.toString(), request.copy(scheduleId = "other")) }
    }
}
