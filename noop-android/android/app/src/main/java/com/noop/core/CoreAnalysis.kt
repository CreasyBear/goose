package com.noop.core

import android.content.Context
import com.noop.analytics.Baselines
import com.noop.ble.PuffinExperiment
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import org.json.JSONObject

/**
 * Typed app-level facade for core scoring, edit rescoring, and analysis extras (`RC-H4 Wave 2`).
 */
object CoreAnalysis {
    /** The core scores with the body it was last sent ([CoreWearerBody]); this one stands only in a store that never had one. */
    fun analyzeAndWait(
        owner: String,
        profile: ProfileStore,
        effortBanister: Boolean,
        sleepStagerV2: Boolean,
        motionAwareWake: Boolean,
        deepHrvWindow: Boolean,
        dayCycleMode: String,
        healthspan: Boolean,
        rhythmAge: Boolean,
        extras: String,
    ): Boolean = profile.entered().let { body ->
        CoreRuntime.analyzeAndWait(
            owner, body.ageYears ?: 0, body.sex.orEmpty(), body.weightKg ?: 0.0, body.heightCm ?: 0.0, body.maxHeartRate ?: 0,
            effortBanister, sleepStagerV2, motionAwareWake, deepHrvWindow,
            dayCycleMode, healthspan, rhythmAge, extras,
        )
    }

    fun rescoreAfterEdit(day: String, days: Int = 21): Boolean =
        CoreRuntime.rescoreAfterEdit(day, days)

    fun extras(
        context: Context,
        profile: ProfileStore,
        spo2CandidateDisplay: Boolean,
        historyRescore: Boolean = false,
        rawMutation: Boolean = false,
        afterOffload: Boolean = false,
        backstop: Boolean = false,
    ): String = JSONObject().apply {
        put("sleepStagerMethod", PuffinExperiment.from(context).sleepStagerMethod)
        put("spo2CandidateDisplay", spo2CandidateDisplay)
        put("effortStrengthBonus", CoreFeatures.effortStrengthBonus(context))
        put("historyRescore", historyRescore)
        put("afterOffload", afterOffload)
        put("backstop", backstop)
        put("hrMaxNeverManual", profile.hrMaxNeverManual)
        if (rawMutation) put("analysisCause", "rawMutation")
        put("hrvBaselineEpoch", NoopPrefs.of(context).getLong(Baselines.hrvBaselineEpochKey, 0L).toDouble())
        put("recoveryBaselineEpoch", NoopPrefs.of(context).getLong(Baselines.recoveryBaselineEpochKey, 0L).toDouble())
        put("waistCm", profile.waistCm)
        put("formulaLog", CoreEnergyPlan.formulaLog(context))
        put("stepTicksPerStep", profile.stepTicksPerStep)
        put("stepsManualCoefficient", profile.stepsManualCoefficient)
        put("stepsCalibrationCoefficient", profile.stepsCalibrationCoefficient)
        put("stepsCalibrationSampleDays", profile.stepsCalibrationSampleDays)
        put("stepsCalibrationConfidence", profile.stepsCalibrationConfidence)
        put("stepsCalibrationManual", profile.stepsCalibrationManual)
        put("stepsHasBankedMotion", profile.stepsHasBankedMotion)
    }.toString()

    internal fun analysisWitness(): String? = CoreRuntime.analysisWitness()

    fun today(): String? = CoreRuntime.today()

    fun tally(): String? = CoreRuntime.tally()
}
