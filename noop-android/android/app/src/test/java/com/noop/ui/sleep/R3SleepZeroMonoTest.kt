package com.noop.ui.sleep

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.rememberGooseDateFormats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.LocalTime

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
class R3SleepZeroMonoTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun sleepRecoveryStrainTrendsHaveZeroMonoUsages() {
        val uiDir = listOf(
            "src/main/java/com/noop/ui",
            "app/src/main/java/com/noop/ui",
            "noop-android/android/app/src/main/java/com/noop/ui",
        ).map(::File).first { it.isDirectory }
        val monoToken = Regex("""\b(?:GooseMonoFamily|MonoMetric|MonoValue|MonoValueStrong|MonoLabel|MonoCaption|MonoTick)\b""")
        val hits = listOf("sleep", "recovery", "strain", "trends").flatMap { pkg ->
            File(uiDir, pkg).walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { f ->
                    monoToken.findAll(f.readText()).map { "${f.relativeTo(uiDir)}: ${it.value}" }.toList()
                }.toList()
        }
        assertEquals("Expected zero Mono* or GooseMonoFamily usages across all 4 Areas: $hits", emptyList<String>(), hits)
    }

    @Test
    fun sleepCircadianTimingCorridorTicksUseInterCaptionInsteadOfMonoTick() {
        val day = LocalDate.of(2026, 12, 5)
        val model = GooseSleepCircadianMath.evaluate(selectedDate = day, nights = emptyList())
        lateinit var activeDates: GooseDateFormats
        compose.setContent {
            GooseTheme {
                activeDates = rememberGooseDateFormats()
                SleepCircadianTiming(
                    model = model,
                    onOpenSleepPlanner = {},
                    onOpenSriMetric = {},
                )
            }
        }
        compose.waitForIdle()
        val start = GooseSleepCircadianMath.CORRIDOR_START_CLOCK_MIN
        val end = (start + GooseSleepCircadianMath.CORRIDOR_SPAN_MINUTES) % 1440
        for (tickLabel in listOf(activeDates.time(LocalTime.of(start / 60, start % 60)), activeDates.time(LocalTime.of(end / 60, end % 60)))) {
            val out = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(tickLabel, useUnmergedTree = true).fetchSemanticsNode()
                .config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(out)
            assertTrue("Expected text layout for $tickLabel", out.isNotEmpty())
            val style = out.first().layoutInput.style
            assertEquals(12f, style.fontSize.value, 0.01f)
            assertEquals(GooseType.Caption.fontFamily, style.fontFamily)
            assertNotEquals(GooseType.DiagnosticsMono.fontFamily, style.fontFamily)
        }
    }
}
