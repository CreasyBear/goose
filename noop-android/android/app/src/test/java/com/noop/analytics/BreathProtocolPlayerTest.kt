package com.noop.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden vectors for content-driven breath protocols (holds + Presence tempos): the catalog's stage sequences that
 * the Swift `BreathProtocolPlayerTests.swift` schedules. The Kotlin player itself was never called in production and
 * is gone; these cases now pin the catalog data (phase, duration, label per stage) the cue vectors were built from.
 */
class BreathProtocolPlayerTest {

    private fun phasesAndDurations(proto: BreathProtocol): List<Pair<BreathPhase, Int>> =
        proto.stages.map { it.type to it.durationMs }

    @Test
    fun test_negative_stage_duration_clamps_and_schedules_safely() {
        val stage = BreathStage(BreathPhase.INHALE, -1)
        val proto = BreathProtocol(
            id = "negative_duration",
            title = "Negative duration",
            subtitle = "",
            edu = "",
            mode = BreathProtocolMode.PLAYABLE,
            category = BreathProtocolCategory.ANS,
            recommendedDurationMs = 1_000,
            stages = listOf(stage),
        )

        assertEquals(0, stage.durationMs)
        assertEquals(0, proto.cycleDurationMs)
    }

    @Test
    fun test_box_one_cycle_cues() {
        val proto = BreathProtocolCatalog.protocolById("box_4_4_4_4")!!
        assertEquals(
            listOf(
                BreathPhase.INHALE to 4_000,
                BreathPhase.HOLD to 4_000,
                BreathPhase.EXHALE to 4_000,
                BreathPhase.HOLD to 4_000,
            ),
            phasesAndDurations(proto),
        )
        assertEquals(16_000, proto.cycleDurationMs)
    }

    @Test
    fun test_deep_and_478() {
        val deep = BreathProtocolCatalog.protocolById("deep_4_2_6")!!
        assertEquals(
            listOf(
                BreathPhase.INHALE to 4_000,
                BreathPhase.HOLD to 2_000,
                BreathPhase.EXHALE to 6_000,
            ),
            phasesAndDurations(deep),
        )
        val fse = BreathProtocolCatalog.protocolById("four_seven_eight")!!
        // Cue offsets 0, 4 000, 11 000 within one 19 000 ms cycle.
        assertEquals(listOf(4_000, 7_000, 8_000), fse.stages.map { it.durationMs })
        assertEquals(19_000, fse.cycleDurationMs)
        assertEquals(
            listOf(BreathPhase.INHALE, BreathPhase.HOLD, BreathPhase.EXHALE),
            fse.stages.map { it.type },
        )
    }

    @Test
    fun test_nadi_labels_and_cycle() {
        val proto = BreathProtocolCatalog.protocolById("nadi_shodhana")!!
        assertEquals(24_000, proto.cycleDurationMs)
        assertEquals(6, proto.stages.size)
        assertTrue(proto.stages.all { it.durationMs > 0 })
        assertEquals("Inhale left", proto.stages[0].label)
        assertEquals("Exhale right", proto.stages[2].label)
        assertEquals("Exhale left", proto.stages[5].label)
    }

    @Test
    fun test_presence_regular_and_punching() {
        val reg = BreathProtocolCatalog.protocolById("presence_regular")!!
        assertEquals(
            listOf(
                BreathPhase.INHALE to 3_800,
                BreathPhase.EXHALE to 3_800,
            ),
            phasesAndDurations(reg),
        )
        val punch = BreathProtocolCatalog.protocolById("presence_punching")!!
        assertEquals(3_800, punch.cycleDurationMs)
        assertEquals(BreathPhase.INHALE, punch.stages.first().type)
        assertEquals(1_900, punch.stages.first().durationMs)
    }

    @Test
    fun test_guided_schedules_empty() {
        for (id in listOf("kapalabhati", "holotropic", "wim_hof", "shamanic")) {
            val proto = BreathProtocolCatalog.protocolById(id)!!
            assertEquals(BreathProtocolMode.GUIDED, proto.mode)
        }
    }

    @Test
    fun test_catalog_contains_expected_ids() {
        val ids = BreathProtocolCatalog.all.map { it.id }.toSet()
        for (need in listOf(
            "relax_4_6",
            "coherence_5_5",
            "box_4_4_4_4",
            "presence_regular",
            "presence_mid",
            "presence_punching",
            "coherent_6_6",
            "wim_hof",
        )) {
            assertTrue("missing $need", ids.contains(need))
        }
    }
}
