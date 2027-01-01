package com.noop.core

import android.content.Context
import com.noop.prefs.ProfileStore
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** K069: the core gets what the wearer entered and nothing else, and what it cannot say is not "nothing entered". */
@RunWith(RobolectricTestRunner::class)
class CoreWearerBodyTest {
    private val profile = ProfileStore(RuntimeEnvironment.getApplication().getSharedPreferences("body_test", Context.MODE_PRIVATE))
    private val sent = mutableListOf<JSONObject>()

    private fun core(answer: (String) -> String?) {
        CoreWearerBody.callSeam = { op, args -> if (op == "write.body") { sent += JSONObject(args); answer(args) } else null }
    }

    @After fun tearDown() { CoreWearerBody.callSeam = null }

    @Test fun upgradeClearsStandInsOnceAndReopeningPreservesRestoredBody() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("body_upgrade", Context.MODE_PRIVATE)
        var stored = """{"weightKg":70,"ageYears":30,"maxHeartRate":190}"""
        CoreWearerBody.callSeam = { op, wire ->
            when (op) {
                "read.body" -> stored
                "write.body" -> wire.also { sent += JSONObject(it); stored = it }
                else -> error(op)
            }
        }
        assertTrue(CoreWearerBody.send(ProfileStore(prefs)))
        assertEquals(0, sent.single().length())
        assertEquals(WearerBody(), CoreWearerBody.read())
        assertTrue(ProfileStore(prefs).sentBlank)
        stored = """{"weightKg":82.5,"ageYears":47}"""
        repeat(2) {
            assertTrue(CoreWearerBody.send(ProfileStore(prefs)))
            assertEquals(WearerBody(weightKg = 82.5, ageYears = 47), CoreWearerBody.read())
            assertEquals(1, sent.size)
        }
    }

    @Test fun onlyWhatWasEnteredIsSent() {
        core { it }
        assertTrue(CoreWearerBody.send(profile))
        assertEquals("nothing entered clears what older builds made up", 0, sent.single().length())
        // Not again: a store restored from another phone keeps its own body.
        assertTrue(CoreWearerBody.send(profile))
        assertEquals(1, sent.size)

        profile.weightKg = 81.5
        assertTrue(CoreWearerBody.send(profile))
        assertEquals(listOf("weightKg"), sent.last().keys().asSequence().toList())
        assertEquals(81.5, sent.last().getDouble("weightKg"), 1e-3)
    }

    /** The core kept a highest heart rate that was the only detail, after the wearer had given it back. */
    @Test fun theLastDetailGivenBackIsClearedInTheCore() {
        core { it }
        profile.hrMaxOverride = 190
        assertTrue(CoreWearerBody.send(profile))
        assertEquals(190, sent.last().getInt("maxHeartRate"))
        profile.hrMaxOverride = 0
        assertTrue(CoreWearerBody.send(profile))
        assertEquals(2, sent.size)
        assertEquals(0, sent.last().length())
        assertTrue(CoreWearerBody.send(profile))
        assertEquals("once is enough", 2, sent.size)
    }

    /** The build before kept one mark for "any body was sent". Read as "an empty one", it left a number that was given back there. */
    @Test fun aNumberGivenBackOnTheBuildBeforeIsClearedToo() {
        fun profile(name: String, vararg numbers: Pair<String, Int>): ProfileStore {
            val prefs = RuntimeEnvironment.getApplication().getSharedPreferences(name, Context.MODE_PRIVATE)
            prefs.edit().putBoolean("body_sent_to_core", true).apply { numbers.forEach { putInt(it.first, it.second) } }.commit()
            return ProfileStore(prefs)
        }
        core { it }
        assertTrue(CoreWearerBody.send(profile("given_back", "hr_max_override" to 0)))
        assertEquals(0, sent.single().length())
        // A profile that never had anything stays silent: the store may have come from another phone with a body of its own.
        assertTrue(CoreWearerBody.send(profile("never_entered")))
        assertEquals(1, sent.size)
    }

    @Test fun aSendThatFailedIsSentAgain() {
        core { """{"error":"writeFailed"}""" }
        assertFalse(CoreWearerBody.send(profile))
        assertEquals(BodyInCore.NotYet(BodyInCore.Why.NotSaved), CoreWearerBody.inCore.value)
        core { it }
        assertTrue(CoreWearerBody.send(profile))
        assertEquals(BodyInCore.Current, CoreWearerBody.inCore.value)
        assertEquals(2, sent.size)
    }

    @Test fun aFailedReadIsNotAnEmptyBody() {
        assertNull(CoreWearerBody.parse("""{"error":"readFailed"}"""))
        assertNull(CoreWearerBody.parse(null))
        assertEquals(WearerBody(sex = "female", ageYears = 41), CoreWearerBody.parse("""{"sex":"female","ageYears":41,"weightKg":null,"missing":["weight","height"]}"""))
    }
}
