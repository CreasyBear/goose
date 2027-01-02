package com.noop.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The one body rule every PK call sends (spec §1.1): the measured weigh-in unless the wearer overrode it, else the
 * profile weight, else 75 kg; the profile's sex, else "unspecified" and never "male".
 */
class CoreBodyContextTest {

    @Test
    fun theLatestWeighInWinsOverTheProfileWeight() {
        val body = CoreBodyContext.resolve(
            profileWeightKg = 75.0, profileSex = "male", manualWeightOverride = false, latestWeighInKg = 92.4,
        )
        assertEquals(92.4, body.weightKg, 0.0)
        assertEquals("male", body.sex)
    }

    @Test
    fun aManualOverrideKeepsTheProfileWeightEvenWithAWeighIn() {
        val body = CoreBodyContext.resolve(
            profileWeightKg = 81.0, profileSex = "female", manualWeightOverride = true, latestWeighInKg = 92.4,
        )
        assertEquals(81.0, body.weightKg, 0.0)
        assertEquals("female", body.sex)
    }

    @Test
    fun aManualOverrideWithNoProfileWeightStillIgnoresTheWeighIn() {
        // The override says "do not take weight from a measurement", so the weigh-in is out either way: with no profile
        // weight left to use, the standard body's 75 kg is what remains.
        val body = CoreBodyContext.resolve(
            profileWeightKg = null, profileSex = "male", manualWeightOverride = true, latestWeighInKg = 92.4,
        )
        assertEquals(CoreBodyContext.STANDARD_WEIGHT_KG, body.weightKg, 0.0)
    }

    @Test
    fun theProfileWeightIsUsedWhenThereIsNoWeighIn() {
        val body = CoreBodyContext.resolve(
            profileWeightKg = 60.5, profileSex = "female", manualWeightOverride = false, latestWeighInKg = null,
        )
        assertEquals(60.5, body.weightKg, 0.0)
    }

    @Test
    fun withNoWeightAtAllTheStandardBodyIsUsed() {
        val body = CoreBodyContext.resolve(
            profileWeightKg = null, profileSex = null, manualWeightOverride = false, latestWeighInKg = null,
        )
        assertEquals(CoreBodyContext.STANDARD_WEIGHT_KG, body.weightKg, 0.0)
        assertEquals(CoreBodyContext.UNSPECIFIED_SEX, body.sex)
    }

    /** The core's `PkBodyContext` initialiser throws on these, so they are dropped here, before the wire. */
    @Test
    fun aWeightThatIsNotFiniteOrNotPositiveIsDropped() {
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0.0, -0.0, -70.0)) {
            val fromWeighIn = CoreBodyContext.resolve(
                profileWeightKg = 70.0, profileSex = "male", manualWeightOverride = false, latestWeighInKg = bad,
            )
            assertEquals("weigh-in $bad", 70.0, fromWeighIn.weightKg, 0.0)
            val fromProfile = CoreBodyContext.resolve(
                profileWeightKg = bad, profileSex = "male", manualWeightOverride = false, latestWeighInKg = null,
            )
            assertEquals("profile $bad", CoreBodyContext.STANDARD_WEIGHT_KG, fromProfile.weightKg, 0.0)
        }
    }

    /**
     * A measured weigh-in is only this wearer's body above 20 kg, the floor the iPhone's own weight readers use: a
     * scale read in stone or pounds, a child or a pet on the mat all land under it, and the profile's own weight is
     * the better answer there. A typed weight is not a reading and is not filtered.
     */
    @Test
    fun aWeighInUnderTwentyKilogramsIsNotThisWearersBody() {
        fun weighIn(kg: Double?) = CoreBodyContext.resolve(
            profileWeightKg = 81.0, profileSex = "female", manualWeightOverride = false, latestWeighInKg = kg,
        ).weightKg
        assertEquals("15 kg is a scale in the wrong unit", 81.0, weighIn(15.0), 0.0)
        assertEquals("20 kg exactly is still not a wearer", 81.0, weighIn(20.0), 0.0)
        assertEquals("20.5 kg is", 20.5, weighIn(20.5), 0.0)
        assertEquals("0 kg", 81.0, weighIn(0.0), 0.0)
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -70.0)) {
            assertEquals("weigh-in $bad", 81.0, weighIn(bad), 0.0)
        }
        // With no profile weight either, the standard body - never the bad reading.
        assertEquals(
            CoreBodyContext.STANDARD_WEIGHT_KG,
            CoreBodyContext.resolve(null, "female", manualWeightOverride = false, latestWeighInKg = 15.0).weightKg,
            0.0,
        )
        assertEquals(20.0, CoreBodyContext.MIN_MEASURED_WEIGHT_KG, 0.0)
    }

    @Test
    fun anUnsetOrBlankSexIsUnspecifiedAndNeverMale() {
        for (raw in listOf(null, "", "   ")) {
            val body = CoreBodyContext.resolve(
                profileWeightKg = 75.0, profileSex = raw, manualWeightOverride = false, latestWeighInKg = null,
            )
            assertEquals("sex ${raw.orEmpty()}", CoreBodyContext.UNSPECIFIED_SEX, body.sex)
        }
    }

    @Test
    fun theSexTheWearerSetIsPassedThroughAsItIs() {
        for (raw in listOf("male", "female", "nonbinary")) {
            val body = CoreBodyContext.resolve(
                profileWeightKg = 75.0, profileSex = raw, manualWeightOverride = false, latestWeighInKg = null,
            )
            assertEquals(raw, body.sex)
        }
    }

    /** A weight nobody gave goes to the core as missing, through the phone's own curves and back too. A given 75 kg is a given one. */
    @Test
    fun aWeightNobodyGaveIsNotSentAsAWeight() {
        val nobody = CoreBodyContext.resolve(null, "female", manualWeightOverride = false, latestWeighInKg = null)
        assertEquals(null, nobody.givenWeightKg)
        assertEquals(nobody, CoreBodyContext.Body.of(nobody.forCurves()))
        val given = CoreBodyContext.resolve(75.0, "female", manualWeightOverride = false, latestWeighInKg = null)
        assertEquals(75.0, given.givenWeightKg!!, 0.0)
    }
}
