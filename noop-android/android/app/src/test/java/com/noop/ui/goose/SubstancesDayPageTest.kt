package com.noop.ui.goose


import com.noop.ui.biohack.SubstancesScreen
import com.noop.ui.biohack.createDoseEventForSpec
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.test.core.app.ApplicationProvider
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneId

/** The Substances day: headline, the chart, an entry that opens its dose, and a door that carries its value. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class SubstancesDayPageTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun dayShowsHeadlineChartEntryAndDoorsWithValues() {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dose = createDoseEventForSpec(
            id = "day-caffeine", spec = PkCompoundCatalog.CAFFEINE, quantity = DoseQuantity(95.0, DoseUnit.MG),
            // An hour ago (never before today's start), so the dose is already taken and on board at any wall-clock hour;
            // a fixed 08:00 was still in the future before 08:00 and the test failed then.
            takenAtEpochSec = maxOf(today.atStartOfDay(zone).toEpochSecond() + 60, java.time.Instant.now().epochSecond - 3_600),
        )
        BiohackStoreProvider.get(app).logDose(dose)
        var opened: Pair<String, Long>? = null
        compose.setContent {
            GooseTheme { SubstancesScreen(selectedDate = today, onBack = {}, onOpenDoseDetail = { id, day -> opened = id to day }) }
        }
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("CAFFEINE AT BEDTIME")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("CAFFEINE AT BEDTIME").assertExists()
        compose.onNodeWithText(com.noop.ui.designsystem.keepClausesWhole("1 entry · 1 on board")).assertExists()
        compose.onNodeWithTag("pk_waterfall").performScrollTo().assertExists()
        // Entry rows are lazy items below the first screen; bring them in before matching (the chart call-out carries the same text).
        compose.onNode(androidx.compose.ui.test.hasScrollToIndexAction()).performTouchInput { swipeUp() }
        compose.waitForIdle()
        compose.onAllNodes(hasText("95 mg", substring = true) and hasClickAction()).onLast().performScrollTo().performClick()
        assertEquals(dose.id to today.toEpochDay(), opened)
        compose.onNodeWithText("Library").performScrollTo().assertExists()
        compose.onNodeWithText("compounds").performScrollTo().assertExists()
    }
}
