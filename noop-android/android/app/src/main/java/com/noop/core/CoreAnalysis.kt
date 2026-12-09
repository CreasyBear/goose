package com.noop.core

import android.content.Context
import com.noop.analytics.Baselines
import com.noop.ble.PuffinExperiment
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Typed app-level facade for core scoring, edit rescoring, and analysis extras (`RC-H4 Wave 2`).
 */
object CoreAnalysis {
    fun analyzeAndWait(
        owner: String,
        age: Int,
        sex: String,
        weightKg: Double,
        heightCm: Double,
        hrMaxOverride: Int,
        effortBanister: Boolean,
        sleepStagerV2: Boolean,
        motionAwareWake: Boolean,
        deepHrvWindow: Boolean,
        dayCycleMode: String,
        healthspan: Boolean,
        rhythmAge: Boolean,
        extras: String,
    ): Boolean = CoreRuntime.analyzeAndWait(
        owner, age, sex, weightKg, heightCm, hrMaxOverride,
        effortBanister, sleepStagerV2, motionAwareWake, deepHrvWindow,
        dayCycleMode, healthspan, rhythmAge, extras,
    )

    fun rescoreAfterEdit(day: String, days: Int = 21): Boolean =
        CoreRuntime.rescoreAfterEdit(day, days)

    fun extras(
        context: Context,
        profile: ProfileStore,
        dismissedSleep: List<Pair<Long, Long>>,
        dismissedWorkouts: List<Pair<Long, Long>>,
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
        put("dismissedSleep", JSONArray(dismissedSleep.map { "${it.first}:${it.second}" }))
        put("dismissedWorkouts", JSONArray(dismissedWorkouts.map { "${it.first}:${it.second}" }))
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
