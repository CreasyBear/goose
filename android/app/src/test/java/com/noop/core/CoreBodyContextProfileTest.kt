package com.noop.core

import android.content.Context
import com.noop.biohack.AndroidPkTelemetrySource
import com.noop.prefs.ProfileStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The owner's rule over the body the core holds: "unspecified" when the wearer never chose a sex (spec §1.1).
 */
@RunWith(RobolectricTestRunner::class)
class CoreBodyContextProfileTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun store(): ProfileStore = ProfileStore.from(context)

    /** No weigh-in: this test is about the sex, and the core's library is not loaded in a JVM test anyway. */
    private fun pkBody() = runBlocking { CoreBodyContext.forPk(context) { null } }

    @Before
    fun clearTheProfile() {
        context.getSharedPreferences(ProfileStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        // The core answers with what the Profile page sent it.
        CoreWearerBody.callSeam = { op, _ -> if (op == "read.body") CoreWearerBody.args(store().entered()).toString() else null }
    }

    @After
    fun removeTheCore() {
        CoreWearerBody.callSeam = null
    }

    @Test
    fun withNoSexStoredThePkBodyIsUnspecified() {
        assertNull(store().sex)
        assertEquals(CoreBodyContext.UNSPECIFIED_SEX, pkBody().sex)
    }

    @Test
    fun withMaleStoredThePkBodyIsMale() {
        store().sex = "male"
        assertEquals("male", pkBody().sex)
    }

    @Test
    fun withFemaleStoredThePkBodyIsFemale() {
        store().sex = "female"
        assertEquals("female", pkBody().sex)
    }

    /** A blank value is not a choice: the PK body treats it as unset, as it treats a missing key. */
    @Test
    fun aBlankStoredSexIsNotAChoice() {
        store().sex = "   "
        assertNull(store().sex)
        assertEquals(CoreBodyContext.UNSPECIFIED_SEX, pkBody().sex)
    }

    /** The weight half of the rule still runs over the real profile: no weigh-in leaves the profile's own weight. */
    @Test
    fun theProfileWeightStillReachesThePkBodyWithNoWeighIn() {
        store().weightKg = 81.0
        assertEquals(81.0, pkBody().weightKg, 1e-6)
    }

    /**
     * The loader's own telemetry source answers the same body as the resolver, which is what makes Today, Strain,
     * Recovery, Food and the Doses day model one wearer. It used to read the defaulting `sex` getter, so a wearer who
     * never chose one was modelled as a man: Widmark's `r` 0.68 instead of 0.615 spreads a drink through 51.0 L
     * instead of 46.1 L for a 75 kg body, so the same drink's peak falls about 10% (and rises about 11% the other
     * way, which is the direction this change moves it).
     */
    @Test
    fun theLoadersTelemetrySourceAnswersTheOneBody() {
        val telemetry = AndroidPkTelemetrySource(context)
        assertEquals(CoreBodyContext.UNSPECIFIED_SEX, telemetry.readBodyContext().sex)

        store().sex = "female"
        store().weightKg = 60.5
        store().manualWeightOverride = true
        val resolved = pkBody()
        val fromTelemetry = telemetry.readBodyContext()
        assertEquals(resolved.weightKg, fromTelemetry.weightKg, 0.0)
        assertEquals(resolved.sex, fromTelemetry.sex)
        assertEquals(60.5, fromTelemetry.weightKg, 1e-6)
        assertEquals("female", fromTelemetry.sex)
    }
}
