package com.noop.ble

import com.noop.NoopApplication
import com.noop.analytics.Baselines
import com.noop.analytics.IntelligenceEngine
import com.noop.analytics.IntelligencePersistence
import com.noop.analytics.RegistryDayOwnerSource
import com.noop.ble.control.StrapOperationalTruth
import com.noop.core.CoreAnalysis
import com.noop.core.CoreFeatures
import com.noop.core.CoreShadowHost
import com.noop.core.StrapNativeSession
import com.noop.prefs.HrvWindow
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.UnitPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Application-owned maintenance pass executed by `:ble-control`'s `StrapMaintenance` scheduler.
 */
internal suspend fun maintainSelectedStrap(noopApp: NoopApplication, deviceId: String, full: Boolean): Boolean {
    val appContext = noopApp.applicationContext
    val repository = noopApp.repository
    noopApp.awaitActiveDeviceId()
    if (noopApp.activeDeviceId != deviceId) return false
    val epoch = StrapNativeSession.activeSelection
    fun currentOwner() = noopApp.activeDeviceId == deviceId && epoch === StrapNativeSession.activeSelection
    val ble = noopApp.ble
    val profileStore = ProfileStore.from(appContext)
    if (!NoopPrefs.tsHealDone(appContext) || NoopPrefs.tsHealPending(appContext)) {
        NoopPrefs.setTsHealPending(appContext, false)
        try {
            val purged = repository.healImplausibleTimestamps()
            if (purged > 0) ble.externalLog("Heal #547: purged $purged rows with implausible timestamps")
            NoopPrefs.setTsHealDone(appContext)
        } catch (failure: Exception) {
            NoopPrefs.setTsHealPending(appContext, true)
            throw failure
        }
    }
    if (!currentOwner() || NoopPrefs.tsHealPending(appContext)) return false
    runCatching {
        IntelligenceEngine.runEffortRescoreIfNeeded(
            repo = repository,
            profile = profileStore.toUserProfile(),
            importedDeviceId = deviceId,
            maxHROverride = profileStore.effectiveHrMaxForCore.takeIf { it > 0 }?.toDouble(),
            flagGet = {
                !IntelligencePersistence.historyRepairIsPending(
                    effortDone = NoopPrefs.effortRescoreDone(appContext),
                    sleepWearDone = NoopPrefs.sleepWearRescoreDone(appContext),
                )
            },
            flagSet = {
                NoopPrefs.setEffortRescoreDone(appContext)
                NoopPrefs.setSleepWearRescoreDone(appContext)
            },
            ownerSource = RegistryDayOwnerSource(noopApp.deviceRegistry),
            preserveUnscoredHistory = true,
        )
    }.onFailure { if (it is CancellationException) throw it }
    currentCoroutineContext().ensureActive()
    if (!currentOwner()) return false
    val native = IntelligenceEngine.coreOwnsScores()
    if (native) {
        CoreShadowHost.ensureStarted(appContext, deviceId, followActive = false)
        if (!CoreShadowHost.flushAndAwaitQueuedEvents() || !currentOwner()) return false
    }
    var legacyAnalyzeFp: String? = null
    val scored = if (native) {
        withContext(Dispatchers.IO) {
            val experiment = PuffinExperiment.from(appContext)
            val profile = profileStore.toUserProfile()
            CoreAnalysis.analyzeAndWait(
                deviceId,
                profile.age.toInt(),
                profile.sex,
                profile.weightKg,
                profile.heightCm,
                profileStore.effectiveHrMaxForCore,
                effortBanister = NoopPrefs.banisterEffort(appContext),
                sleepStagerV2 = experiment.experimentalSleepV2,
                motionAwareWake = experiment.motionAwareWake,
                deepHrvWindow = UnitPrefs.hrvWindow(appContext) == HrvWindow.DEEP_SLEEP,
                dayCycleMode = NoopPrefs.dayCycleMode(appContext).persistedValue,
                healthspan = CoreFeatures.healthspan(appContext),
                rhythmAge = CoreFeatures.rhythmAge(appContext),
                extras = CoreAnalysis.extras(
                    appContext,
                    profileStore,
                    rawMutation = !full,
                    backstop = !full,
                    dismissedSleep = repository.dismissedSleeps(deviceId).map { it.startTs to it.endTs },
                    dismissedWorkouts = repository.dismissedDetectedUnion(deviceId).map { it.startTs to it.endTs },
                    spo2CandidateDisplay = NoopPrefs.spo2CandidateDisplay(appContext),
                ),
            )
        }
    } else {
        val analyzeFp = repository.analysisFingerprint()
        legacyAnalyzeFp = analyzeFp
        val analyzeHasNewData = analyzeFp != NoopPrefs.analyzeWatermark(appContext)
        if (analyzeHasNewData) ble.externalLog("re-score: trigger=idle newData=yes")
        if (analyzeHasNewData || full) {
            try {
                IntelligenceEngine.stepsHasMotionSink = { hasMotion ->
                    profileStore.stepsHasBankedMotion = hasMotion
                }
                IntelligenceEngine.analyzeRecent(
                    repo = repository,
                    profile = profileStore.toUserProfile(),
                    importedDeviceId = deviceId,
                    maxHROverride = profileStore.effectiveHrMaxForCore.takeIf { it > 0 }?.toDouble(),
                    ownerSource = RegistryDayOwnerSource(noopApp.deviceRegistry),
                    manualStepCoefficient = profileStore.stepsManualOverride,
                    persistStepsCalibration = { cal ->
                        profileStore.stepsCalibrationCoefficient = cal.coefficient
                        profileStore.stepsCalibrationSampleDays = cal.sampleDays
                        profileStore.stepsCalibrationConfidence = cal.confidence
                        profileStore.stepsCalibrationManual = cal.manual
                    },
                    stepsMotionCacheGet = { NoopPrefs.stepsMotionCache(appContext) },
                    stepsMotionCacheSet = { NoopPrefs.setStepsMotionCache(appContext, it) },
                    baselineEpoch = NoopPrefs.of(appContext).getLong(Baselines.hrvBaselineEpochKey, 0L).toDouble(),
                    recoveryEpoch = NoopPrefs.of(appContext).getLong(Baselines.recoveryBaselineEpochKey, 0L).toDouble(),
                    diag = { line -> ble.externalLog(line) },
                    useExperimentalSleepV2 = PuffinExperiment.from(appContext).experimentalSleepV2,
                    useMotionAwareWake = PuffinExperiment.from(appContext).motionAwareWake,
                    sleepTraceSink =
                        if (com.noop.testcentre.TestCentre.from(appContext).active(com.noop.testcentre.TestDomain.SLEEP)) {
                            { line -> ble.externalLog(line, com.noop.testcentre.TestDomain.SLEEP) }
                        } else null,
                    recoveryTraceSink =
                        if (com.noop.testcentre.TestCentre.from(appContext).active(com.noop.testcentre.TestDomain.RECOVERY)) {
                            { line -> ble.externalLog(line, com.noop.testcentre.TestDomain.RECOVERY) }
                        } else null,
                    stepsTraceSink =
                        if (com.noop.testcentre.TestCentre.from(appContext).active(com.noop.testcentre.TestDomain.STEPS)) {
                            { line -> ble.externalLog(line, com.noop.testcentre.TestDomain.STEPS) }
                        } else null,
                    universalSink =
                        if (com.noop.testcentre.TestCentre.from(appContext).active(com.noop.testcentre.TestDomain.UNIVERSAL)) {
                            { line -> ble.externalLog(line, com.noop.testcentre.TestDomain.UNIVERSAL) }
                        } else null,
                    workoutsTraceSink =
                        if (com.noop.testcentre.TestCentre.from(appContext).active(com.noop.testcentre.TestDomain.WORKOUTS)) {
                            { line -> ble.externalLog(line, com.noop.testcentre.TestDomain.WORKOUTS) }
                        } else null,
                    hrvTraceSink =
                        if (com.noop.testcentre.TestCentre.from(appContext).active(com.noop.testcentre.TestDomain.HRV)) {
                            { line -> ble.externalLog(line, com.noop.testcentre.TestDomain.HRV) }
                        } else null,
                    deepHrvWindow = UnitPrefs.hrvWindow(appContext) == HrvWindow.DEEP_SLEEP,
                    spo2CandidateDisplay = NoopPrefs.spo2CandidateDisplay(appContext),
                    effortMethod = NoopPrefs.effortMethod(appContext),
                    dayCycleMode = NoopPrefs.dayCycleMode(appContext),
                )
                true
            } finally {
                IntelligenceEngine.stepsHasMotionSink = null
            }
        } else {
            false
        }
    }
    if (!scored || !currentOwner()) return false
    ble.noteScore(deviceId, StrapOperationalTruth.Scoring.CURRENT)
    legacyAnalyzeFp?.let { NoopPrefs.setAnalyzeWatermark(appContext, it) }
    NoopPrefs.of(appContext).edit().putLong("score.lastPassAt", System.currentTimeMillis() / 1000).apply()
    return true
}
