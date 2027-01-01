package com.noop.ui.twin

import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.TwinStateId
import com.noop.ui.twin.TwinStateReadout.Signals
import com.noop.ui.twin.TwinStateReadout.Violation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Kotlin half of the readout contract; `TwinStateReadoutTests.swift` asserts the same strings and sweep digest. */
class TwinStateReadoutTest {
    private val full = Signals(
        heartRateBpm = 58, restingHrBpm = 52, sleepMinutes = 462.0, workoutZone = 5, caffeineActiveMg = 141.6,
        caffeineAtBedtimeMg = 38.2, lastMealKcal = 640, sailingTacks = 14,
    )

    private fun violations(text: String, maxLength: Int? = TwinStateReadout.MAX_LENGTH) = TwinStateReadout.violations(text, maxLength)

    @Test
    fun everyStateHasItsExactLineAndSpokenForm() {
        val sleeping = full.copy(inSleepWindow = true)
        val resting = full.copy(restModeActive = true)
        val cases = listOf(
            live(TwinStateId.OFF_WRIST, full, "Strap off wrist · No live reading", "The strap is off the wrist. No live reading."),
            live(TwinStateId.Z4_Z5_SPRINT, full, "Hard effort · HR 58 · Zone 5", "Hard effort. Heart rate 58 beats per minute. Zone 5."),
            live(TwinStateId.BREATHWORK_FLOAT, full, "Breathwork · HR 58", "Breathwork. Heart rate 58 beats per minute."),
            live(TwinStateId.SAILING_REGATTA, full, "Sailing · HR 58 · 14 tacks", "Sailing. Heart rate 58 beats per minute. 14 tacks."),
            live(
                TwinStateId.BATEMAN_WIRED_EYE, full, "Caffeine near bedtime · 38 mg at bed",
                "Caffeine near bedtime. 38 milligrams of caffeine at bedtime.",
            ),
            live(TwinStateId.SLEEP_LOAF, sleeping, "Sleep window · HR 58", "In the sleep window. Heart rate 58 beats per minute."),
            live(TwinStateId.SLEEP_LOAF, resting, "Rest mode · HR 58", "Rest mode. Heart rate 58 beats per minute."),
            live(TwinStateId.SLEEP_LOAF, full, "Low recovery · HR 58", "Low recovery. Heart rate 58 beats per minute."),
            live(
                TwinStateId.POST_MEAL_PECK_GULP, full, "After a meal · 640 kcal · HR 58",
                "After a meal. 640 kilocalories. Heart rate 58 beats per minute.",
            ),
            live(
                TwinStateId.CAFFEINE_PEAK, full, "Caffeine peak · 142 mg active · HR 58",
                "Caffeine peak. 142 milligrams of caffeine active. Heart rate 58 beats per minute.",
            ),
            live(
                TwinStateId.IDLE_PERCH, full, "Calm baseline · HR 58 · Sleep 7h 42m",
                "Calm baseline. Heart rate 58 beats per minute. Sleep 7 hours 42 minutes.",
            ),
            Case(null, TwinStateReadout.day0Empty, "No data yet · Connect a source", "No data yet. Connect a source to begin."),
            Case(null, TwinStateReadout.calibrating(2, 4), "Calibrating · Night 2 of 4", "Calibrating. Night 2 of 4."),
            Case(
                null, TwinStateReadout.stale(16), "Baseline stale · No valid night in 16 nights",
                "The baseline is stale. No valid night in the last 16 nights.",
            ),
            Case(
                null, TwinStateReadout.pastDay(full), "Past day · Resting HR 52 · Sleep 7h 42m",
                "Past day. Resting heart rate 52 beats per minute. Sleep 7 hours 42 minutes.",
            ),
        )
        for (case in cases) {
            assertEquals(case.text, case.readout.text)
            assertEquals(case.spoken, case.readout.accessibilityLabel)
            assertTrue(case.text, case.readout.isValid)
        }
        assertEquals("every SM-25 state has a golden line", TwinStateId.entries.toSet(), cases.mapNotNull { it.state }.toSet())
    }

    private data class Case(val state: TwinStateId?, val readout: TwinStateReadout, val text: String, val spoken: String)

    private fun live(state: TwinStateId, signals: Signals, text: String, spoken: String) =
        Case(state, TwinStateReadout.live(state, signals), text, spoken)

    @Test
    fun missingOrImplausibleReadingsAreLeftOut() {
        assertEquals("Calm baseline", TwinStateReadout.live(TwinStateId.IDLE_PERCH).text)
        assertEquals("Calm baseline.", TwinStateReadout.live(TwinStateId.IDLE_PERCH).accessibilityLabel)
        val wild = Signals(
            heartRateBpm = 301, restingHrBpm = 19, sleepMinutes = Double.NaN, workoutZone = 6,
            caffeineActiveMg = Double.POSITIVE_INFINITY, caffeineAtBedtimeMg = 0.0, lastMealKcal = 0, sailingTacks = 0,
        )
        for (state in TwinStateId.entries) {
            if (state == TwinStateId.OFF_WRIST) continue
            assertFalse(state.name, '·' in TwinStateReadout.live(state, wild).text)
        }
        assertEquals("Past day", TwinStateReadout.pastDay(wild).text)
        assertEquals(
            "Caffeine near bedtime · 61 mg active",
            TwinStateReadout.live(TwinStateId.BATEMAN_WIRED_EYE, Signals(caffeineActiveMg = 61.0, caffeineAtBedtimeMg = 0.2)).text,
        )
        assertEquals("Sailing · 1 tack", TwinStateReadout.live(TwinStateId.SAILING_REGATTA, Signals(sailingTacks = 1)).text)
        assertEquals(
            "Calm baseline. Sleep 1 hour 1 minute.",
            TwinStateReadout.live(TwinStateId.IDLE_PERCH, Signals(sleepMinutes = 61.0)).accessibilityLabel,
        )
        assertEquals(
            "Caffeine peak. 1 milligram of caffeine active.",
            TwinStateReadout.live(TwinStateId.CAFFEINE_PEAK, Signals(caffeineActiveMg = 1.2)).accessibilityLabel,
        )
    }

    @Test
    fun countsAreClampedToWhatCanBeTrue() {
        assertEquals("Calibrating · Night 4 of 4", TwinStateReadout.calibrating(9, 4).text)
        assertEquals("Calibrating · Night 0 of 1", TwinStateReadout.calibrating(-3, 0).text)
        assertEquals("Baseline stale · No valid night in 999 nights", TwinStateReadout.stale(40_000).text)
        assertEquals("Baseline stale · No valid night in 0 nights", TwinStateReadout.stale(-1).text)
    }

    @Test
    fun aPastDayNeverQuotesALiveReading() {
        val readout = TwinStateReadout.pastDay(full)
        assertFalse("HR 58" in readout.text)
        assertFalse("Heart rate 58" in readout.accessibilityLabel)
    }

    @Test
    fun signalsAreReadFromTheMachineSnapshot() {
        val snap = GooseTwinSignalSnapshot(
            monotonicElapsedMs = 0, wallEpochSec = 0, civilDateIso = "2026-12-15", localMinuteOfDay = 600, inSleepWindow = true,
            restingHrBpm = 52, sleepMinutes = 462.0, liveBpm = 58, activeWorkoutZone = 2, caffeineActiveNowMg = 141.6,
            caffeineAtBedtimeMg = 38.2, lastMealKcal = 640, restModeActive = true, sailingTackCountToday = 14,
        )
        assertEquals(full.copy(workoutZone = 2, inSleepWindow = true, restModeActive = true), Signals(snap))
    }

    /**
     * 4,000 pseudo-random states and signals, boundary values included: every line fits, both strings pass the
     * validator, and the digest of all of them equals the constant `TwinStateReadoutTests.swift` asserts on iOS.
     */
    @Test
    fun sweepFitsValidatesAndMatchesTheIosDigest() {
        val rng = Lcg(0x5EED_2026L)
        val digest = Fnv1a64()
        var longest = 0
        val seenLive = mutableSetOf<TwinStateId>()
        repeat(4_000) {
            val signals = Signals(
                heartRateBpm = rng.pick(listOf(null, 19, 20, 58, 171, 300, 301)),
                restingHrBpm = rng.pick(listOf(null, 19, 52, 300)),
                sleepMinutes = rng.pick(listOf(null, 0.4, 0.5, 61.0, 462.0, 2880.0, 2881.0)),
                workoutZone = rng.pick(listOf(null, 0, 1, 4, 5, 6)),
                caffeineActiveMg = rng.pick(listOf(null, 0.4, 1.0, 141.6, 9999.0, 10_000.0)),
                caffeineAtBedtimeMg = rng.pick(listOf(null, 0.0, 38.2, 9999.0)),
                lastMealKcal = rng.pick(listOf(null, 0, 1, 640, 99_999, 100_000)),
                sailingTacks = rng.pick(listOf(null, 0, 1, 14, 9999, 10_000)),
                inSleepWindow = rng.next(2) == 1,
                restModeActive = rng.next(2) == 1,
            )
            val make: () -> TwinStateReadout = when (val index = rng.next(13)) {
                9 -> { -> TwinStateReadout.day0Empty }
                10 -> {
                    val night = rng.next(8) - 1
                    val of = listOf(4, 0, 14, 1200)[rng.next(4)]
                    { -> TwinStateReadout.calibrating(night, of) }
                }
                11 -> {
                    val nights = rng.next(1200) - 5
                    { -> TwinStateReadout.stale(nights) }
                }
                12 -> { -> TwinStateReadout.pastDay(signals) }
                else -> {
                    val state = TwinStateId.entries[index]
                    seenLive += state
                    { -> TwinStateReadout.live(state, signals) }
                }
            }
            val readout = make()
            assertTrue(readout.text, readout.text.length <= TwinStateReadout.MAX_LENGTH)
            assertEquals(readout.text, emptyList<Violation>(), violations(readout.text))
            assertEquals(readout.accessibilityLabel, emptyList<Violation>(), violations(readout.accessibilityLabel, null))
            assertFalse(readout.accessibilityLabel, '·' in readout.accessibilityLabel)
            assertEquals("deterministic", readout, make())
            longest = maxOf(longest, readout.text.length)
            digest.add(readout.text)
            digest.add(readout.accessibilityLabel)
        }
        assertEquals(TwinStateId.entries.toSet(), seenLive)
        assertEquals("the longest line the sweep reaches", LONGEST, longest)
        assertEquals(SWEEP_DIGEST, digest.hex)
    }

    // Negative controls: the validator and the length guard fail on bad input.

    @Test
    fun validatorRejectsOversizedSnakeCaseAndBannedInput() {
        val oversized = "Calm baseline · HR 58 · Sleep 7h 42m · Resting HR 52 · Zone 2"
        assertTrue(oversized.length > TwinStateReadout.MAX_LENGTH)
        assertEquals(listOf(Violation.TOO_LONG), violations(oversized))
        assertEquals(emptyList<Violation>(), violations("a".repeat(56)))
        assertEquals(listOf(Violation.TOO_LONG), violations("a".repeat(57)))
        assertEquals("a spoken label has no length limit", emptyList<Violation>(), violations(oversized, null))

        assertEquals(listOf(Violation.SNAKE_CASE, Violation.ENUM_TOKEN), violations("IDLE_PERCH · HR 58"))
        assertEquals(listOf(Violation.SNAKE_CASE, Violation.ENUM_TOKEN), violations("bateman_wired_eye"))
        assertEquals(listOf(Violation.SNAKE_CASE), violations("off_wrist"))
        for (state in TwinStateId.entries) {
            assertTrue(state.name, Violation.SNAKE_CASE in violations(state.name))
            val camel = state.name.lowercase().split('_').mapIndexed { i, part -> if (i == 0) part else part.replaceFirstChar(Char::uppercase) }
            assertTrue(state.name, Violation.ENUM_TOKEN in violations(camel.joinToString("")))
        }
        assertEquals(listOf(Violation.ENUM_TOKEN), violations("bateman wired eye"))
        assertEquals(listOf(Violation.ENUM_TOKEN), violations("Sleep loaf · HR 52"))

        assertEquals(listOf(Violation.BANNED_TERM), violations("MG strap connected"))
        assertEquals("lower-case mg is milligrams", emptyList<Violation>(), violations("38 mg at bed"))
        assertEquals(emptyList<Violation>(), violations("38 Mg at bed"))
        assertEquals(listOf(Violation.BANNED_TERM), violations("Chrono · 07:10"))
        assertEquals(listOf(Violation.BANNED_TERM), violations("Last Caf 14:00"))
        assertEquals(emptyList<Violation>(), violations("Last Caffeine 14:00"))
        assertEquals(listOf(Violation.BANNED_TERM), violations("DUE RIGHT NOW"))
        assertEquals(listOf(Violation.BANNED_TERM), violations("Spacetime Seam"))
        assertEquals(listOf(Violation.BANNED_TERM), violations("Micro Oscilloscope"))

        assertEquals(listOf(Violation.CHEERLEADING), violations("Great night! Keep it up"))
        assertEquals(listOf(Violation.CHEERLEADING), violations("Nice work · HR 58"))
        assertEquals(listOf(Violation.CHEERLEADING), violations("Tip: swipe here"))
        assertEquals(listOf(Violation.ILLEGAL_CHARACTER), violations("Calm baseline 🪿"))
        assertEquals(listOf(Violation.ILLEGAL_CHARACTER), violations("Calm — baseline"))
        assertEquals(listOf(Violation.EMPTY), violations("   "))
        assertEquals(listOf(Violation.EMPTY), violations(""))

        assertFalse(TwinStateReadout("IDLE_PERCH", "Calm baseline.").isValid)
        assertFalse(TwinStateReadout("Calm baseline", "idle_perch").isValid)
    }

    @Test
    fun aFactThatDoesNotFitIsDroppedWithItsSpokenForm() {
        val head = TwinStateReadout.phrase("Calm baseline")
        val fits = TwinStateReadout.phrase("x".repeat(40), "forty")
        assertEquals(56, TwinStateReadout.compose(head, listOf(fits)).text.length)
        val long = TwinStateReadout.phrase("x".repeat(41), "forty one")
        val short = TwinStateReadout.phrase("HR 58", "Heart rate 58 beats per minute")
        val cut = TwinStateReadout.compose(head, listOf(long, short))
        assertEquals("Calm baseline", cut.text)
        assertEquals("Calm baseline.", cut.accessibilityLabel)
        val kept = TwinStateReadout.compose(head, listOf(short, null, long))
        assertEquals("Calm baseline · HR 58", kept.text)
        assertEquals("Calm baseline. Heart rate 58 beats per minute.", kept.accessibilityLabel)
    }

    /** The 64-bit LCG (Knuth's MMIX constants) of the Swift test, on wrapping `Long` arithmetic. */
    private class Lcg(private var state: Long) {
        fun next(bound: Int): Int {
            state = state * 6_364_136_223_846_793_005L + 1_442_695_040_888_963_407L
            return ((state ushr 33) % bound).toInt()
        }

        fun <T> pick(values: List<T>): T = values[next(values.size)]
    }

    /** FNV-1a over UTF-8, one `0x0A` after each string. */
    private class Fnv1a64 {
        private var hash = 0xcbf29ce484222325uL.toLong()

        fun add(text: String) {
            for (byte in text.toByteArray(Charsets.UTF_8)) step(byte.toInt() and 0xFF)
            step(0x0A)
        }

        private fun step(byte: Int) {
            hash = (hash xor byte.toLong()) * 0x100000001b3L
        }

        val hex: String
            get() = java.lang.Long.toHexString(hash)
    }

    private companion object {
        const val LONGEST = 45
        const val SWEEP_DIGEST = "5f46861850e68a6f"
    }
}
