package com.noop.core

import android.app.Application
import com.noop.protocol.StandardHrContact
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The core says where the last stretch of readings began. Only the beats since then belong to it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class LiveHeartReadingsTest {
    private val kept = LiveHeartReadings().apply {
        add(HeartArrival(60, listOf(1_000, 1_001), atMs = 10_000L, worn = true), 60)
        add(HeartArrival(70, listOf(850), atMs = 60_250L, worn = true), 70)
        add(HeartArrival(71, listOf(840, 845), atMs = 61_250L, worn = true), 71)
    }

    @After fun clear() { CoreRecord.callSeam = null }

    private fun beats(answer: String?): List<Int> {
        CoreRecord.callSeam = { _, _ -> answer }
        return kept.read().beats
    }

    @Test fun theBeatsFromBeforeASilenceAreNotTheLiveOnes() {
        val stretches = """[[{"at":10.0,"bpm":60}],[{"at":60.25,"bpm":70},{"at":61.25,"bpm":71}]]"""
        assertEquals(listOf(850, 840, 845), beats("""{"bpm":71,"stretches":$stretches}"""))
        assertEquals("nothing is live", emptyList<Int>(), beats("""{"bpm":null,"stretches":$stretches}"""))
        assertEquals("the core did not answer", emptyList<Int>(), beats(null))
    }

    /** The core cannot see from a beat that it is the light of a table, so it gets the word with each reading, and beats apart. */
    @Test fun theCoreGetsTheWordAboutSkinAndTheHrvOnlyBeatsOfTheRunningStretch() {
        val kept = LiveHeartReadings().apply {
            add(HeartArrival(61, listOf(700), atMs = 10_200L, worn = true, contact = StandardHrContact.SUPPORTED_NOT_DETECTED), 61)
            add(HeartArrival(62, listOf(990), atMs = 11_100L, worn = true, contact = StandardHrContact.SUPPORTED_DETECTED), 62)
        }
        val asked = ArrayList<JSONObject>()
        CoreRecord.callSeam = { _, args ->
            asked += JSONObject(args)
            """{"bpm":62,"stretches":[[{"at":11.1,"bpm":62}]],"hrv":{"ms":${40 + asked.size}}}"""
        }
        val heart = kept.read()
        val readings = asked.first().getJSONArray("readings")
        assertEquals(listOf("supported_not_detected", "supported_detected"), List(2) { readings.getJSONObject(it).getString("contact") })
        assertEquals(listOf(990), heart.beats)
        assertEquals("asked again without the beat of the table", 1, asked.last().getJSONArray("beats").length())
        assertEquals("and that answer counts", 42.0, heart.hrvMs!!, 0.0)

        CoreRecord.callSeam = { _, _ -> """{"bpm":null,"stretches":[],"hrv":{"ms":41}}""" }
        assertNull("no live heart rate, no HRV", kept.read().hrvMs)
    }
}
