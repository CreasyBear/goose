package com.noop.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.DailyTrialObservation
import com.noop.biohack.EffectDirection
import com.noop.biohack.Nof1ProtocolEngine
import com.noop.biohack.PrimaryMetric
import com.noop.biohack.ProtocolState
import com.noop.corebridge.BehavioursAdapter
import com.noop.presentTrials
import com.noop.readmodel.TrialCommand
import com.noop.readmodel.TrialOutcome
import com.noop.readmodel.TrialsIntent
import com.noop.readmodel.TrialsRequest
import com.noop.readmodel.TrialsState
import com.noop.ui.designsystem.GooseTheme
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TrialAnswerIT {
    @get:Rule val compose = createComposeRule()

    @Test fun confoundedTrialShowsItsOwnReasonWithoutClaimingTheRawDifference() {
        val reason = "Adherence 0.0% fell below 80% pre-registered floor."
        val state = TrialsState(
            3L, 1L, "2026-12-28", "UTC", "live", emptyList(), listOf("T-618", "T-620"),
            0, 40.0, listOf("CONFOUNDED", "INCONCLUSIVE"), listOf("Cedar", "Orchid"),
            emptyList(), emptyList(), emptyList(), 38.0, 42.0,
            outcomes = mapOf("T-618" to TrialOutcome(40.0, 38.0, 42.0, reason)),
        )
        compose.setContent { GooseTheme { TrialsPage(state) {} } }
        compose.onNodeWithText("reliable", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("0.0%", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("80%", substring = true).assertExists()
        compose.onNodeWithText("+40", substring = true).assertDoesNotExist()
        compose.onNodeWithText("confirmed", substring = true).assertDoesNotExist()
    }

    @Test fun anEarlierMeasuredDayCanBeAnsweredWhenTheSelectedNightIsMissing() {
        val measured = DailyTrialObservation("2026-12-20", 71.25)
        val trial = Nof1ProtocolEngine.createFrozenTrial(
            "T-101", "H-101", "Synthetic", "Null", "Orchid", 200.0, "daily",
            PrimaryMetric.HRV_MS, EffectDirection.INCREASE, frozenAtEpochSec = 1_795_000_000L,
        ).copy(state = ProtocolState.ACTIVE_STACK, activeObservations = listOf(measured))
        var payload = BiohackJsonCodec.encodeTrial(trial)
        var writes = 0
        val request = TrialsRequest(3L, "live", 0L, 1_797_944_400L, "2026-12-22", "UTC", "T-101", null)
        val sent = mutableListOf<TrialsIntent>()
        try {
            BehavioursAdapter.runtimeAvailableOverride = { true }
            BehavioursAdapter.hostGenerationProvider = { 3L }
            BehavioursAdapter.hostJournalPathProvider = { "/tmp/synthetic-trial.sqlite" }
            BehavioursAdapter.runtimeCallOverride = { op, raw ->
                val args = JSONObject(raw)
                val reply = JSONObject()
                when (op) {
                    "biohack.journalRevision", "read.day" -> Unit
                    "biohack.metabolicRead" -> reply.put("payloadJson", JSONObject.NULL)
                    "biohack.trialRead" -> reply.put("payloadsJson", JSONArray().apply {
                        if (args.getString("op") == "listTrials") put(payload)
                    })
                    "biohack.trialWrite" -> {
                        payload = args.getString("payloadJson")
                        writes++
                        reply.put("ok", true).put("changed", true)
                    }
                    else -> error(op)
                }
                reply.put("journalRevision", writes).toString()
            }
            val page = presentTrials(runBlocking { checkNotNull(BehavioursAdapter.trials(request).getOrNull()) })
            compose.setContent {
                GooseTheme {
                    TrialsContent(page, { sent.add(it) }, false, {}, Modifier.verticalScroll(rememberScrollState()))
                }
            }
            compose.onNodeWithText("Record night").assertDoesNotExist()
            compose.onNodeWithTag("trials.missed.2026-12-20").assertHasClickAction()
            compose.onNodeWithTag("trials.taken.2026-12-20").performScrollTo().assertIsDisplayed().performClick()
            val intent = compose.runOnIdle { sent.single() }
            assertEquals("T-101", intent.entityId)
            assertEquals("active_taken:2026-12-20", intent.draftId)
            val cmd = TrialCommand("live", intent.generation, checkNotNull(intent.dayISO), page.zoneID,
                "answer", page.sourceRevision, intent.entityId, "T-101", checkNotNull(intent.draftId))
            assertTrue(runBlocking { BehavioursAdapter.applyTrial(cmd).isOk })
            assertEquals(1, writes)
            assertEquals(measured.copy(doseTaken = true), BiohackJsonCodec.decodeTrial(payload).activeObservations.single())
        } finally {
            BehavioursAdapter.resetForTest()
        }
    }
}
