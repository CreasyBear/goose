package com.noop.ui.goose

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The live capture deck's files carry no inline date pattern, type size or raw spacing. (The layout cases that measured
 * the dose tab drew a test-only copy of a retired screen and are gone.)
 */
class DoseCaptureLayoutTest {
    @Test
    fun theFourFilesCarryNoDatePatternsInlineTypeSizesOrRawSpacing() {
        val dir = File(System.getProperty("noop.mainJavaRoot") ?: "src/main/java", "com/noop/ui")
        val files = listOf("capture/GooseCaptureDeck.kt", "presenter/CapturePresenter.kt", "goose/GooseDoseLoggerScreen.kt", "goose/GooseIntakeCaptureSheet.kt", "goose/GooseIntakeStagingState.kt")
        val spacing = Regex("""(padding|spacedBy|Spacer|PaddingValues)""")
        val dp = Regex("""(?<![\w.])(\d+(?:\.\d+)?)\.dp\b""")
        for (name in files) {
            val src = movedGooseSource(dir, name)
            assertTrue("$name has ofPattern", !src.contains("ofPattern") && !src.contains("DateTimeFormatter"))
            assertTrue("$name has an inline .sp", !Regex("""\d\.sp\b""").containsMatchIn(src))
            val raw = src.lines().filter { line ->
                spacing.containsMatchIn(line) && !line.contains("toPx") && !line.contains("heightIn") &&
                    dp.findAll(line).any { it.groupValues[1].toDouble() != 0.0 }
            }
            assertTrue("$name raw dp spacing: $raw", raw.isEmpty())
        }
    }
}
