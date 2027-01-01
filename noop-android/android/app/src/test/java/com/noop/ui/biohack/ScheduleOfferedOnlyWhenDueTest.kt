package com.noop.ui.biohack

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.ui.designsystem.GooseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Library offers a scheduled dose only on a day that has a slot for it: a weekly dose between two weeks is not offered. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScheduleOfferedOnlyWhenDueTest {
    @get:Rule val compose = createComposeRule()

    private fun suggestion(id: String, spec: PkCompoundSpec, due: Boolean) = PkScheduledDoseSuggestion(
        scheduleId = id, compoundId = spec.id, compoundName = spec.name, stepIndex = 0, stepLabel = "", quantity = DoseQuantity(200.0, DoseUnit.MG),
        route = Route.ORAL, formulation = Formulation.IMMEDIATE_RELEASE, intervalHours = 168.0,
        dueLabel = if (due) "Due 08:00" else "Next in 3 days", isDue = due,
    )

    @Test fun aScheduleThatIsNotDueCannotBeLoggedFromTheLibrary() {
        val logged = mutableListOf<String>()
        val due = suggestion("due", ClinicalCatalog.CAFFEINE, due = true)
        val notDue = suggestion("later", ClinicalCatalog.MAGNESIUM_GLYCINATE, due = false)
        compose.setContent { GooseTheme { ScheduledSuggestionsBlock(listOf(notDue, due)) { logged += it.scheduleId } } }
        compose.onAllNodesWithText("Scheduled · Due today", substring = true).assertCountEquals(1)
        compose.onNodeWithText("Scheduled · Due today", substring = true).performClick()
        compose.runOnIdle { assertEquals(listOf("due"), logged) }
    }
}
