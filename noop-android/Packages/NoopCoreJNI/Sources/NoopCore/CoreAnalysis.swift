import Foundation
#if canImport(Darwin)
import Darwin
#elseif canImport(Android)
import Android
#elseif canImport(Glibc)
import Glibc
#endif
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore

/// The daily analysis on the core's own store (Android plan D-5, parity plan 1.1): what the Apple apps get from
/// `Repository` and `ProfileStore`, answered by the same shared code (`StrandCore`) over the core's store, with the
/// profile and the wearer's choices handed in by the Android app. Only the screen refreshes and the Apple-only
/// follow-ups (the HealthKit rewrite) have no counterpart.
public enum CoreAnalysis {
    /// The wearer's profile as the Android app holds it.
    public struct Profile: Sendable, Equatable {
        public var age: Int, sex: String, weightKg: Double, heightCm: Double, hrMaxOverride: Int
        /// The waist the Navy body-fat method reads (AgeLess lean mass), 0 when not entered.
        public var waistCm: Double
        /// The step estimate's calibration, as the Apple `ProfileStore` holds it (AgeLess steps).
        public var stepTicksPerStep: Double, stepsManualCoefficient: Double
        public var stepsCalibrationCoefficient: Double, stepsCalibrationSampleDays: Int
        public var stepsCalibrationConfidence: Double, stepsCalibrationManual: Bool, stepsHasBankedMotion: Bool
        public init(age: Int, sex: String, weightKg: Double, heightCm: Double, hrMaxOverride: Int, waistCm: Double = 0,
                    stepTicksPerStep: Double = 1, stepsManualCoefficient: Double = 0,
                    stepsCalibrationCoefficient: Double = 0, stepsCalibrationSampleDays: Int = 0,
                    stepsCalibrationConfidence: Double = 0, stepsCalibrationManual: Bool = false,
                    stepsHasBankedMotion: Bool = false) {
            self.age = age; self.sex = sex; self.weightKg = weightKg; self.heightCm = heightCm
            self.hrMaxOverride = hrMaxOverride; self.waistCm = waistCm
            self.stepTicksPerStep = stepTicksPerStep; self.stepsManualCoefficient = stepsManualCoefficient
            self.stepsCalibrationCoefficient = stepsCalibrationCoefficient
            self.stepsCalibrationSampleDays = stepsCalibrationSampleDays
            self.stepsCalibrationConfidence = stepsCalibrationConfidence
            self.stepsCalibrationManual = stepsCalibrationManual; self.stepsHasBankedMotion = stepsHasBankedMotion
        }
    }

    /// The wearer's analysis choices as the Android app holds them (the same keys the Apple `AppAnalysisHost` reads):
    /// the sleep stager, the wake check, the nightly HRV window, the day start and the two Lab
    /// passes, AgeLess and the daily rhythm. `standard` is what an install that never touched them gets on either
    /// platform.
    public struct Settings: Sendable, Equatable {
        /// The Android Banister switch, ignored by the core since #2438; retained for the legacy JNI ABI.
        public var effortBanister: Bool, motionAwareWake: Bool, deepHrvWindow: Bool
        public var sleepStagerMethod: SleepStager.Method
        public var sleepStagerV2: Bool {
            get { sleepStagerMethod.usesV2Stages }
            set { sleepStagerMethod = newValue ? .v2 : .v1 }
        }
        public var dayCycleMode: String?
        public var healthspan: Bool, rhythmAge: Bool
        /// The nights and detected workouts the wearer deleted, as "startTs:endTs" tokens (Apple: UserDefaults
        /// `sleep.dismissedSessions` and `workouts.dismissedDetected`; Android: the Room tombstones).
        public var dismissedSleepSpans: [String], dismissedWorkoutSpans: [String]
        /// The VO₂max the wearer entered, the day it was measured and the weight then; 0 when none.
        public var manualVO2max: Double, manualVO2maxDay: String, manualVO2maxWeightKg: Double
        /// The activity level the wearer chose for the fitness estimate (1 to 7), 0 for the automatic one.
        public var activityLevelOverride: Int
        /// Whether the energy model calibrates against a watch's active energy (Apple: Energy Plan setting).
        public var energyCalibration: Bool
        /// The Energy Plan's current formula, matching Apple's default before a plan is configured.
        public var basalFormula = BmrFormulaLog.decode("").current
        /// Manual baseline recalibration anchors, in Unix seconds; zero means no recalibration.
        public var hrvBaselineEpoch: Double = 0, recoveryBaselineEpoch: Double = 0
        /// Tracks whether `applyExtras` explicitly supplied an epoch (allowing `0` to clear persisted state).
        public var hasExplicitHrvBaselineEpoch = false, hasExplicitRecoveryBaselineEpoch = false
        /// Lab: the strap's SpO₂ estimate is kept for the Blood Oxygen tile (Apple `noopSpo2CandidateDisplay`).
        public var spo2CandidateDisplay = false
        /// Lab: rated strength sessions add to Effort (`StrengthEffort`); the extras key `effortStrengthBonus`.
        public var effortStrengthBonus = false
        /// The wearer never set a max-HR override (`ProfileStore.hrMaxNeverManual`); the extras key `hrMaxNeverManual`.
        public var hrMaxNeverManual = false
        /// One pass over every day with raw heart rate, unchanged days reused, as Apple runs when the strength
        /// switch flips (`reanalyzeHistoryReusingUnchangedDays`); the extras key `historyRescore`.
        public var historyRescore = false
        public var rawMutation = false
        /// The pass answers a completed strap offload, as Apple's `AppModel` runs that one: skipped when no sensor
        /// row moved since the last pass, and every day whose raw inputs did not move kept from its stored row
        /// instead of derived again. The extras key `afterOffload`. A setting or a repair still derives the window.
        public var afterOffload = false
        /// The pass answers a steady-state maintenance backstop tick (`StrapMaintenance`): deferred while
        /// backgrounded (`RescoreBackgroundPolicy`, `isRealUpdate: false`), and an instant no-op in foreground
        /// when unchanged (`force: false, skipIfUnchanged: true, allowDayReuse: true`). The extras key `backstop`.
        public var backstop = false
        var forceHistoryScan = false
        var permitsReuse: Bool { (historyRescore || rawMutation || afterOffload || backstop) && !forceHistoryScan }
        public init(effortBanister: Bool, sleepStagerV2: Bool, motionAwareWake: Bool, deepHrvWindow: Bool,
                    dayCycleMode: String?, healthspan: Bool = false, rhythmAge: Bool = false,
                    dismissedSleepSpans: [String] = [], dismissedWorkoutSpans: [String] = [],
                    manualVO2max: Double = 0, manualVO2maxDay: String = "", manualVO2maxWeightKg: Double = 0,
                    activityLevelOverride: Int = 0, energyCalibration: Bool = false,
                    sleepStagerMethod: SleepStager.Method? = nil) {
            self.effortBanister = effortBanister
            self.sleepStagerMethod = sleepStagerMethod ?? (sleepStagerV2 ? .v2 : .v1)
            self.motionAwareWake = motionAwareWake; self.deepHrvWindow = deepHrvWindow; self.dayCycleMode = dayCycleMode
            self.healthspan = healthspan; self.rhythmAge = rhythmAge
            self.dismissedSleepSpans = dismissedSleepSpans; self.dismissedWorkoutSpans = dismissedWorkoutSpans
            self.manualVO2max = manualVO2max; self.manualVO2maxDay = manualVO2maxDay
            self.manualVO2maxWeightKg = manualVO2maxWeightKg
            self.activityLevelOverride = activityLevelOverride; self.energyCalibration = energyCalibration
        }

        /// The entered VO₂max as the energy model and AgeLess take it (Apple `FitnessPreferences.manualEntry`).
        var manualEntry: PeakMETResolver.ManualEntry? {
            guard manualVO2max > 0, manualVO2max.isFinite, manualVO2maxDay.count == 10 else { return nil }
            return .init(vo2max: manualVO2max, day: manualVO2maxDay,
                         weightKg: manualVO2maxWeightKg > 0 ? manualVO2maxWeightKg : nil)
        }

        public static let standard = Settings(effortBanister: false, sleepStagerV2: true, motionAwareWake: false,
                                              deepHrvWindow: false, dayCycleMode: nil, sleepStagerMethod: .v3)

        /// What the pass reads, the experiments the Android app has no switch for left off.
        public var analysisSettings: AnalysisSettings {
            AnalysisSettings(spo2CandidateDisplay: spo2CandidateDisplay,
                             sleepStagerV2: sleepStagerV2, motionAwareWake: motionAwareWake,
                             deepHrvWindow: deepHrvWindow, dayCycleMode: .persisted(dayCycleMode),
                             rhythmAge: rhythmAge, healthspan: healthspan,
                             hrvBaselineEpoch: hrvBaselineEpoch, recoveryBaselineEpoch: recoveryBaselineEpoch,
                             traces: [], effortStrengthBonus: effortStrengthBonus,
                             sleepStagerMethod: sleepStagerMethod, hrMaxNeverManual: hrMaxNeverManual)
        }
    }

    /// Applies the Android app's further choices, sent as one JSON object so the JNI signature stays short: the
    /// deleted nights and workouts (`dismissedSleep`, `dismissedWorkouts`, "start:end" tokens), the waist and the
    /// step estimate's calibration (the `ProfileStore` names), and the fitness inputs the Apple Energy Plan holds
    /// (`manualVO2max`, `manualVO2maxDay`, `manualVO2maxWeightKg`, `activityLevelOverride`, `energyCalibration`, `formulaLog`)
    /// the Lab's `spo2CandidateDisplay` and the two manual baseline-recalibration anchors.
    /// Absent keys keep their defaults, the values an untouched Apple install has.
    public static func applyExtras(_ json: String, to settings: inout Settings, profile: inout Profile) {
        settings.rawMutation = false
        settings.afterOffload = false
        settings.backstop = false
        guard let data = json.data(using: .utf8),
              let o = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
        settings.rawMutation = o["analysisCause"] as? String == "rawMutation"
        if let raw = o["sleepStagerMethod"] as? String, let method = SleepStager.Method(rawValue: raw) {
            settings.sleepStagerMethod = method
        }
        if let raw = o["formulaLog"] as? String { settings.basalFormula = BmrFormulaLog.decode(raw).current }
        func double(_ k: String) -> Double? { (o[k] as? NSNumber)?.doubleValue }
        func int(_ k: String) -> Int? { (o[k] as? NSNumber)?.intValue }
        func bool(_ k: String) -> Bool? { (o[k] as? NSNumber)?.boolValue }
        if let v = o["dismissedSleep"] as? [String] { settings.dismissedSleepSpans = v }
        if let v = o["dismissedWorkouts"] as? [String] { settings.dismissedWorkoutSpans = v }
        if let v = double("manualVO2max") { settings.manualVO2max = v }
        if let v = o["manualVO2maxDay"] as? String { settings.manualVO2maxDay = v }
        if let v = double("manualVO2maxWeightKg") { settings.manualVO2maxWeightKg = v }
        if let v = int("activityLevelOverride") { settings.activityLevelOverride = v }
        if let v = bool("energyCalibration") { settings.energyCalibration = v }
        if let v = double("hrvBaselineEpoch") {
            settings.hrvBaselineEpoch = v
            settings.hasExplicitHrvBaselineEpoch = true
        }
        if let v = double("recoveryBaselineEpoch") {
            settings.recoveryBaselineEpoch = v
            settings.hasExplicitRecoveryBaselineEpoch = true
        }
        if let v = bool("spo2CandidateDisplay") { settings.spo2CandidateDisplay = v }
        if let v = bool("effortStrengthBonus") { settings.effortStrengthBonus = v }
        if let v = bool("hrMaxNeverManual") { settings.hrMaxNeverManual = v }
        if let v = bool("historyRescore") { settings.historyRescore = v }
        if let v = bool("afterOffload") { settings.afterOffload = v }
        if let v = bool("backstop") { settings.backstop = v }
        if let v = double("waistCm") { profile.waistCm = v }
        if let v = double("stepTicksPerStep"), v > 0 { profile.stepTicksPerStep = v }
        if let v = double("stepsManualCoefficient") { profile.stepsManualCoefficient = v }
        if let v = double("stepsCalibrationCoefficient") { profile.stepsCalibrationCoefficient = v }
        if let v = int("stepsCalibrationSampleDays") { profile.stepsCalibrationSampleDays = v }
        if let v = double("stepsCalibrationConfidence") { profile.stepsCalibrationConfidence = v }
        if let v = bool("stepsCalibrationManual") { profile.stepsCalibrationManual = v }
        if let v = bool("stepsHasBankedMotion") { profile.stepsHasBankedMotion = v }
    }

    /// Today's scores the pass left in the store, as one log-friendly line; nil when today has no computed row.
    public struct Today: Sendable, Equatable {
        public var day: String, charge: Double?, effort: Double?, sleepMinutes: Double?, restingHr: Int?, hrv: Double?
        public var line: String {
            func n(_ v: Double?) -> String { v.map { String(format: "%.1f", $0) } ?? "-" }
            return "day=\(day) charge=\(n(charge)) effort=\(n(effort)) sleepMin=\(n(sleepMinutes)) " +
                "rhr=\(restingHr.map(String.init) ?? "-") hrv=\(n(hrv))"
        }
    }

    private static let lastProfileKey = "core.analysis.lastProfile"

    /// Collect all WHOOP device IDs (explicitly passed, session-registered, DB registry, and canonical "my-whoop")
    /// so `DailyAnalysis` and `StoreReader` always see historical imported baselines alongside the live strap.
    public static func resolvedRegisteredWhoopIds(store: WhoopStore, activeDeviceId: String,
                                                  provided: [String]? = nil) -> [String] {
        var ids: [String] = []
        func appendUnique(_ id: String) {
            let trimmed = id.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty, !ids.contains(trimmed) else { return }
            ids.append(trimmed)
        }
        appendUnique(activeDeviceId)
        for id in (provided ?? []) { appendUnique(id) }
        for id in ShadowSession.registeredWhoopIds { appendUnique(id) }
        if let devices = try? DeviceRegistryStore(dbQueue: store.registryWriter).all() {
            for d in devices where d.brand.caseInsensitiveCompare("WHOOP") == .orderedSame {
                appendUnique(d.id)
            }
        }
        appendUnique(MetricResolver.whoopSource)
        return ids
    }

    private static func persistLastProfile(_ profile: Profile, in store: WhoopStore) {
        let dict: [String: Any] = [
            "age": profile.age,
            "sex": profile.sex,
            "weightKg": profile.weightKg,
            "heightCm": profile.heightCm,
            "hrMaxOverride": profile.hrMaxOverride,
            "waistCm": profile.waistCm,
        ]
        if let data = try? JSONSerialization.data(withJSONObject: dict),
           let json = String(data: data, encoding: .utf8) {
            store.setCoreHostState(json, forKey: lastProfileKey)
        }
    }

    static func loadLastProfile(from store: WhoopStore) -> Profile {
        guard let json = store.coreHostStateString(forKey: lastProfileKey),
              let data = json.data(using: .utf8),
              let o = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return Profile(age: StrainScorer.defaultAge, sex: "", weightKg: 70, heightCm: 175, hrMaxOverride: 0)
        }
        return Profile(
            age: (o["age"] as? NSNumber)?.intValue ?? StrainScorer.defaultAge,
            sex: o["sex"] as? String ?? "",
            weightKg: (o["weightKg"] as? NSNumber)?.doubleValue ?? 70,
            heightCm: (o["heightCm"] as? NSNumber)?.doubleValue ?? 175,
            hrMaxOverride: (o["hrMaxOverride"] as? NSNumber)?.intValue ?? 0,
            waistCm: (o["waistCm"] as? NSNumber)?.doubleValue ?? 0
        )
    }

    /// Snapshot of retained `DailyAnalysis` / `DayCycleIntelligenceIntegration` reuse and invalidations.
    public struct RetainedEngineStats: Sendable, Equatable {
        public let hitCount: Int
        public let missCount: Int
        public let invalidationCount: Int
        public let lastPassReusedEngine: Bool
        public let dayCycleStats: DayCycleIntelligenceIntegration.CacheStats?
    }

    private struct RetainedEngineKey: Equatable {
        let storeId: ObjectIdentifier
        let deviceId: String
        let registeredWhoopIds: [String]
        let profile: Profile
        let dayCycleMode: String?
        let sleepStagerMethod: SleepStager.Method
        let effortStrengthBonus: Bool
        let motionAwareWake: Bool
        let deepHrvWindow: Bool
        let healthspan: Bool
        let rhythmAge: Bool
        let spo2CandidateDisplay: Bool
        let energyCalibration: Bool
        let basalFormula: BasalFormula
        let activityLevelOverride: Int
        let manualVO2max: Double
        let manualVO2maxDay: String
        let manualVO2maxWeightKg: Double
        let dismissedSleepSpans: [String]
        let dismissedWorkoutSpans: [String]
        let hrvBaselineEpoch: Double
        let recoveryBaselineEpoch: Double
        let hrMaxNeverManual: Bool

        init(store: WhoopStore, deviceId: String, registeredWhoopIds: [String],
             profile: Profile, settings: Settings) {
            self.storeId = ObjectIdentifier(store)
            self.deviceId = deviceId
            self.registeredWhoopIds = registeredWhoopIds
            self.profile = profile
            self.dayCycleMode = settings.dayCycleMode
            self.sleepStagerMethod = settings.sleepStagerMethod
            self.effortStrengthBonus = settings.effortStrengthBonus
            self.motionAwareWake = settings.motionAwareWake
            self.deepHrvWindow = settings.deepHrvWindow
            self.healthspan = settings.healthspan
            self.rhythmAge = settings.rhythmAge
            self.spo2CandidateDisplay = settings.spo2CandidateDisplay
            self.energyCalibration = settings.energyCalibration
            self.basalFormula = settings.basalFormula
            self.activityLevelOverride = settings.activityLevelOverride
            self.manualVO2max = settings.manualVO2max
            self.manualVO2maxDay = settings.manualVO2maxDay
            self.manualVO2maxWeightKg = settings.manualVO2maxWeightKg
            self.dismissedSleepSpans = settings.dismissedSleepSpans
            self.dismissedWorkoutSpans = settings.dismissedWorkoutSpans
            self.hrvBaselineEpoch = settings.hrvBaselineEpoch
            self.recoveryBaselineEpoch = settings.recoveryBaselineEpoch
            self.hrMaxNeverManual = settings.hrMaxNeverManual
        }
    }

    @MainActor
    private final class RetainedEngine {
        let key: RetainedEngineKey
        weak var store: WhoopStore?
        let host: Host
        let source: ProfileSource
        let services: StoreServices
        let engine: DailyAnalysis
        var inUse = false

        init(key: RetainedEngineKey, store: WhoopStore, host: Host, source: ProfileSource,
             services: StoreServices, engine: DailyAnalysis) {
            self.key = key; self.store = store; self.host = host
            self.source = source; self.services = services; self.engine = engine
        }
    }

    @MainActor private static var retainedEngine: RetainedEngine?
    @MainActor private static var retainedHitCount = 0
    @MainActor private static var retainedMissCount = 0
    @MainActor private static var retainedInvalidationCount = 0
    @MainActor private static var lastPassReusedEngine = false

    /// Release the retained `DailyAnalysis` and its in-memory `DayCycleIntelligenceIntegration` cache
    /// (called on device switch, session stop, or host-cache reset).
    @MainActor
    public static func invalidateRetainedEngine() {
        if let previous = retainedEngine {
            retainedInvalidationCount += 1
            retainedEngine = nil
            let worker = previous.engine.dayCycleWorker
            Task { await worker.invalidateCache() }
        }
    }

    /// Inspect retained engine reuse counters and current `DayCycleIntelligenceIntegration` cache stats.
    @MainActor
    public static func retainedEngineStats() async -> RetainedEngineStats {
        let dayCycleStats: DayCycleIntelligenceIntegration.CacheStats?
        if let worker = retainedEngine?.engine.dayCycleWorker {
            dayCycleStats = await worker.cacheStats()
        } else {
            dayCycleStats = nil
        }
        return RetainedEngineStats(
            hitCount: retainedHitCount,
            missCount: retainedMissCount,
            invalidationCount: retainedInvalidationCount,
            lastPassReusedEngine: lastPassReusedEngine,
            dayCycleStats: dayCycleStats
        )
    }

    /// Reset retained engine and counters for isolated regression tests.
    @MainActor
    public static func resetRetainedEngineStatsForTesting() {
        retainedEngine = nil
        retainedHitCount = 0
        retainedMissCount = 0
        retainedInvalidationCount = 0
        lastPassReusedEngine = false
    }

    /// Runs the standard daily pass over the last `days` days on `store` and returns today's computed scores.
    @MainActor
    public static func run(store: WhoopStore, deviceId: String, profile: Profile, settings: Settings = .standard,
                           days: Int = 21, registeredWhoopIds: [String]? = nil) async -> Today? {
        await runWithOutcome(store: store, deviceId: deviceId, profile: profile, settings: settings,
                             days: days, registeredWhoopIds: registeredWhoopIds).today
    }

    @MainActor
    static func runWithOutcome(store: WhoopStore, deviceId: String, profile: Profile, settings: Settings,
                                       days: Int, registeredWhoopIds: [String]?) async -> (today: Today?, committed: Bool) {
        persistLastProfile(profile, in: store)
        var effectiveSettings = settings
        if effectiveSettings.hasExplicitHrvBaselineEpoch || effectiveSettings.hrvBaselineEpoch > 0 {
            store.setCoreHostStateDouble(effectiveSettings.hrvBaselineEpoch, forKey: Baselines.hrvBaselineEpochKey)
        } else if let persisted = store.coreHostStateDouble(forKey: Baselines.hrvBaselineEpochKey) {
            effectiveSettings.hrvBaselineEpoch = persisted
        }
        if effectiveSettings.hasExplicitRecoveryBaselineEpoch || effectiveSettings.recoveryBaselineEpoch > 0 {
            store.setCoreHostStateDouble(effectiveSettings.recoveryBaselineEpoch, forKey: Baselines.recoveryBaselineEpochKey)
        } else if let persisted = store.coreHostStateDouble(forKey: Baselines.recoveryBaselineEpochKey) {
            effectiveSettings.recoveryBaselineEpoch = persisted
        }
        let allWhoopIds = resolvedRegisteredWhoopIds(store: store, activeDeviceId: deviceId,
                                                     provided: registeredWhoopIds)
        // A forced full rescore (`full = true`, where `allowDayReuse == false`) invalidates any retained
        // DayCycleIntelligenceIntegration cache before running, then populates and retains a fresh engine for
        // subsequent incremental passes.
        let isFullReset = (effectiveSettings.historyRescore && !effectiveSettings.permitsReuse)
            || (!effectiveSettings.historyRescore && !effectiveSettings.afterOffload
                && !effectiveSettings.backstop && !effectiveSettings.rawMutation)
        let cacheKey = RetainedEngineKey(store: store, deviceId: deviceId, registeredWhoopIds: allWhoopIds,
                                         profile: profile, settings: effectiveSettings)

        let entry: RetainedEngine
        if !isFullReset, let existing = retainedEngine, existing.store === store,
           existing.key == cacheKey, !existing.inUse {
            existing.host.resetForPass(effectiveSettings)
            existing.services.settings = effectiveSettings
            retainedHitCount += 1
            lastPassReusedEngine = true
            entry = existing
        } else {
            let previousInUse = retainedEngine?.inUse == true
            if !previousInUse, let previous = retainedEngine {
                retainedInvalidationCount += 1
                retainedEngine = nil
                let worker = previous.engine.dayCycleWorker
                Task { await worker.invalidateCache() }
            }
            let reader = StoreReader(store: store, activeDeviceId: deviceId, registeredWhoopIds: allWhoopIds)
            let host = Host(effectiveSettings, store: store)
            let source = ProfileSource(profile, store: store)
            source.basalFormula = effectiveSettings.basalFormula
            source.manual = effectiveSettings.manualEntry.map { ($0.day, $0.vo2max) }
            let services = StoreServices(reader: reader, settings: effectiveSettings, host: host,
                                         profile: { [source] in source.analyticsProfile() })
            let engine = DailyAnalysis(services: services, profile: source, deviceId: deviceId, host: host,
                                       messages: { "\($0)" })
            let fresh = RetainedEngine(key: cacheKey, store: store, host: host, source: source,
                                       services: services, engine: engine)
            if !previousInUse {
                retainedEngine = fresh
            }
            retainedMissCount += 1
            lastPassReusedEngine = false
            entry = fresh
        }

        let host = entry.host
        let engine = entry.engine
        entry.inUse = true
        Background.passRunning(true)
        defer {
            entry.inUse = false
            Background.passRunning(false)
        }
        // R5-11: v0.2.0 journaled a forwarded workout peak as this install's max-HR setting. While any entry still
        // holds one, every pass (a backstop or unchanged-watermark offload included) is the history pass that
        // re-scores those days; the pass zeroes the entries only once it completes, so a killed heal retries.
        var needsHrMaxJournalHeal = false
        if effectiveSettings.hrMaxNeverManual && profile.hrMaxOverride == 0 {
            let journal = (try? await store.metricSeries(deviceId: deviceId + "-noop", key: DailyAnalysis.hrmaxEffectiveKey,
                                                         from: "0000-01-01", to: "9999-12-31")) ?? []
            needsHrMaxJournalHeal = journal.contains { Int($0.value.rounded()) > 0 }
        }
        // R5-14c: an install whose computed days were scored under an older Effort recipe re-scores every day with raw
        // heart rate once (each day's signature names its recipe, so a day already on it is reused). Imported rows are
        // never written. A store with no older day (a fresh install) is only marked.
        let recipeMarked = store.coreHostStateString(forKey: DailyAnalysis.strainRecipeKey) == StrainScorer.effortRecipeId
        var recipeChecked = false, needsRecipeRescore = false
        if !recipeMarked, let prints = try? await store.dayScanFingerprints(deviceId: deviceId + "-noop",
                                                                            from: "0000-01-01", to: "9999-12-31") {
            recipeChecked = true
            needsRecipeRescore = prints.values.contains {
                $0.semanticSignature?.contains("effortMethod=\(StrainScorer.effortRecipeId)|") != true
            }
        }
        if needsHrMaxJournalHeal {
            await engine.reanalyzeHistoryReusingUnchangedDays(allowDayReuse: effectiveSettings.permitsReuse,
                                                              triggerLabel: "hrmax-journal-heal")
        } else if needsRecipeRescore {
            await engine.reanalyzeHistoryReusingUnchangedDays(allowDayReuse: effectiveSettings.permitsReuse,
                                                              triggerLabel: "strain-recipe")
        } else if effectiveSettings.historyRescore {
            await engine.reanalyzeHistoryReusingUnchangedDays(allowDayReuse: effectiveSettings.permitsReuse)
        } else if effectiveSettings.afterOffload {
            // Apple's post-offload pass, argument for argument: deriving all 21 days again after every sync
            // is most of a pass's cost, about 70 times a day on a phone that offloads every quarter hour.
            await engine.analyzeRecent(maxDays: days, skipIfUnchanged: true, allowDayReuse: true,
                                       reason: .rawMutation)
        } else if effectiveSettings.backstop {
            // Steady-state foreground backstop tick: instant no-op when unchanged (`force: false, skipIfUnchanged: true`)
            // and reuses unchanged days if new raw data arrived.
            await engine.analyzeRecent(maxDays: days, force: false, skipIfUnchanged: true, allowDayReuse: true,
                                       reason: .rawMutation, triggerLabel: "backstop")
        } else if effectiveSettings.rawMutation {
            let plan = DailyAnalysis.deferredRescorePlan()
            await engine.analyzeRecent(maxDays: days, force: plan.force, skipIfUnchanged: plan.skipIfUnchanged,
                                       allowDayReuse: plan.allowDayReuse, reason: plan.reason)
        } else {
            await engine.analyzeRecent(maxDays: days, force: true, allowDayReuse: false)
        }
        ShadowSession.recordWitness(host.witness, store: store, deviceId: deviceId)
        guard !["failed", "inputsUnavailable"].contains(host.witness.outcome) else { return (nil, false) }
        // Marked only once the recipe pass committed (a pass that returned early or was cancelled retries), or when the
        // store was read and held no older day; never on a cancelled pass.
        if recipeChecked && !Task.isCancelled && (!needsRecipeRescore || host.witness.writeCommitted) {
            store.setCoreHostState(StrainScorer.effortRecipeId, forKey: DailyAnalysis.strainRecipeKey)
        }
        let today = StoreReader.localDayKey(Date())
        guard let row = try? await store.dailyMetrics(deviceId: deviceId + "-noop", from: today, to: today).first
        else { return (nil, host.witness.writeCommitted) }
        return (Today(day: row.day, charge: row.recovery, effort: row.strain, sleepMinutes: row.totalSleepMin,
                     restingHr: row.restingHr, hrv: row.avgHrv), host.witness.writeCommitted)
    }

    static func rescoreEditDays(day: String, minimumDays: Int = 21) -> Int {
        let today = StoreReader.localDayKey(Date())
        var effectiveDays = max(1, minimumDays)
        if let editUtc = HostTimeZone.utcMidnightEpoch(forDayKey: day),
           let todayUtc = HostTimeZone.utcMidnightEpoch(forDayKey: today),
           todayUtc >= editUtc {
            let delta = (todayUtc - editUtc) / 86_400 + 1
            effectiveDays = min(365, max(effectiveDays, delta))
        }
        return effectiveDays
    }

    /// Synchronously rescores the recent window after a user sleep edit, ensuring `day` is covered and
    /// full registered WHOOP IDs (including canonical `"my-whoop"`) feed baselines.
    @MainActor
    public static func rescoreAfterEdit(store: WhoopStore, deviceId: String, day: String,
                                        days: Int = 21, registeredWhoopIds: [String]? = nil,
                                        profile: Profile? = nil, settings: Settings = .standard) async -> Bool {
        let effectiveDays = rescoreEditDays(day: day, minimumDays: days)
        var settings = settings
        settings.rawMutation = false
        settings.afterOffload = false
        settings.backstop = false
        settings.forceHistoryScan = settings.historyRescore
        let resolvedProfile = profile ?? loadLastProfile(from: store)
        return await runWithOutcome(store: store, deviceId: deviceId, profile: resolvedProfile, settings: settings,
                                    days: effectiveDays, registeredWhoopIds: registeredWhoopIds).committed
    }

    @MainActor
    private final class StoreServices: AnalysisDataServices {
        let reader: StoreReader
        var settings: Settings
        let profile: () -> UserProfile
        let host: Host
        var days: [DailyMetric] = []
        private var dataRevision = 0
        private let cardioCache = CardioLoadCache()
        private let stepCache = EnergyStepMovementCache()
        private var latestPeakMET: (day: String, peakMET: Double)?
        init(reader: StoreReader, settings: Settings, host: Host, profile: @escaping () -> UserProfile) {
            self.reader = reader; self.settings = settings; self.host = host; self.profile = profile
        }

        private var maxHR: Double { profile().maxHR ?? Double(StrainScorer.defaultMaxHR()) }
        private var sex: String { profile().sex }

        func storeHandle() async -> WhoopStore? { reader.store }
        func refresh(days nDays: Int) async {
            let today = StoreReader.localDayKey(Date())
            let from = StoreReader.localDayKey(Date().addingTimeInterval(-Double(nDays) * 86_400))
            days = await reader.unionDailyMetrics(from: from, to: today)
            dataRevision &+= 1
        }
        func dailyMetrics(fromDay: String, toDay: String) async -> [DailyMetric] {
            await reader.unionDailyMetrics(from: fromDay, to: toDay)
        }

        // MARK: Training sessions and cardio load (Apple: TrainingSessionFusion, TrainingCardioLoad)

        private func sessions(days: Int) async -> [UnifiedTrainingSession] {
            let now = Int(Date().timeIntervalSince1970)
            return await TrainingSessionResolver.read(reader: reader, from: now - days * 86_400, to: now + 86_400,
                                                      dismissedDetectedSpans: settings.dismissedWorkoutSpans).sessions
        }
        private func price(_ sessions: [UnifiedTrainingSession], budget: Int, recompute: Bool) async
            -> (resolution: TrainingCardioLoadResolution, computed: Int) {
            await CardioLoadPricing.price(sessions, reader: reader, maxHR: maxHR, sex: sex, dataRevision: dataRevision,
                                          cache: cardioCache, budget: budget, recompute: recompute)
        }
        func fillCardioLoadLedger() async {
            let all = await sessions(days: TrainingHistoryWindow.allDays)
            while !Task.isCancelled, await price(all, budget: 200, recompute: false).computed > 0 { await Task.yield() }
        }
        func recomputeCardioLoadHistory() async {
            _ = await price(await sessions(days: TrainingHistoryWindow.allDays), budget: Int.max, recompute: true)
            await cardioCache.removeAll()
        }
        func trainingSessions(from lo: Int, to hi: Int) async -> TrainingSessionFusionResult {
            await TrainingSessionResolver.read(reader: reader, from: lo, to: hi,
                                               dismissedDetectedSpans: settings.dismissedWorkoutSpans)
        }
        func agelessLongSessions(days: Int) async -> [HealthspanVO2.LongSession] {
            let unified = await sessions(days: days)
            let resolution = await price(unified, budget: CardioLoadPricing.cardioLoadSessionBudget, recompute: false).resolution
            let nowTs = Int(Date().timeIntervalSince1970)
            let elevations = (try? await reader.store.workoutElevations(from: nowTs - (days + 1) * 86_400, to: nowTs)) ?? [:]
            return TrainingVO2max.longSessions(unified, resolution: resolution, elevations: elevations,
                                               offset: HostTimeZone.offsetSec(forEpoch: nowTs))
        }

        // MARK: Workouts (Apple: Repository.workoutRows, WorkoutHeartRateFillSeries)

        func workoutRows(days: Int, reconcileHrCap: Int?) async -> [WorkoutRow] {
            // The pass asks with `reconcileHrCap: 0`: the display-only heart-rate reconcile is not part of it.
            let now = Int(Date().timeIntervalSince1970)
            let raw = await reader.rawWorkoutRows(from: now - days * 86_400, to: now + 86_400,
                                                  dismissedDetectedSpans: settings.dismissedWorkoutSpans)
            let deduped = WorkoutSource.dedupCrossSource(raw)
            return await WorkoutHeartRateFills.overlay(deduped.sorted { $0.startTs > $1.startTs }, store: reader.store)
        }
        func fillRecordedWorkoutHeartRate(from: Int, to: Int) async throws -> Int {
            try await WorkoutHeartRateFills.fillRecorded(reader: reader, from: from, to: to, maxHR: maxHR,
                                                         sex: sex).filled
        }
        func fillAppleWorkoutHeartRate(from: Int, to: Int) async throws -> Int {
            try await WorkoutHeartRateFills.fillApple(reader: reader, from: from, to: to, maxHR: maxHR,
                                                      sex: sex).filled
        }

        // MARK: Sleep (Apple: Repository.selfHealEditedStages, dismissedSleepWindows)

        func selfHealEditedStages(from windowStart: Int, to windowEnd: Int, unchangedDays: Set<String>,
                                  tzOffsetSeconds: Int) async -> [CachedSleepSession] {
            let primaryComputed = reader.activeDeviceId + "-noop"
            var edited = ((try? await reader.store.sleepSessions(deviceId: primaryComputed,
                from: windowStart, to: windowEnd, limit: 100_000)) ?? []).filter(\.userEdited)
            let extraIds = (reader.rawComputedReadIds + reader.rawPhysiologyReadIds)
                .filter { $0 != primaryComputed }
            var seenStarts = Set(edited.map(\.startTs))
            for id in extraIds {
                let rows = ((try? await reader.store.sleepSessions(deviceId: id, from: windowStart, to: windowEnd,
                                                                   limit: 100_000)) ?? []).filter { $0.userEdited }
                for r in rows where seenStarts.insert(r.startTs).inserted {
                    edited.append(r)
                }
            }
            return edited
        }
        func dismissedSleepWindows() -> [(start: Int, end: Int)] {
            DismissedSleepSpans.windows(from: settings.dismissedSleepSpans)
        }
        func rawWorkoutRows(from lo: Int, to hi: Int) async -> [WorkoutRow] {
            await reader.rawWorkoutRows(from: lo, to: hi, dismissedDetectedSpans: settings.dismissedWorkoutSpans)
        }
        func dismissedDetectedWorkoutWindows() -> [Range<Int>] {
            WorkoutSource.dismissedWindows(settings.dismissedWorkoutSpans)
        }

        // MARK: Steps, body, weight

        func resolvedSteps(from: String, to: String) async -> MetricSeriesResolution {
            await MetricResolver.resolvedSteps(store: reader.store, actualWhoopSource: reader.activeDeviceId,
                                               from: from, to: to)
        }
        func bodyMetrics(days: Int) async -> BodyMetrics {
            await BodyMetricsReader.read(reader: reader, activeDeviceId: reader.activeDeviceId, days: days)
        }
        func weightSeries(days: Int) async -> [WeightPoint] {
            let now = Date()
            return await WeightSeries.series(
                reader: reader,
                from: StoreReader.localDayKey(now.addingTimeInterval(-Double(days) * 86_400)),
                to: StoreReader.localDayKey(now.addingTimeInterval(86_400)))
        }

        // MARK: Energy (Apple: EnergySeries)

        func energyPeakMETByDay(fromDay: String, toDay: String) async -> [String: Double] {
            await EnergyCorrections.peakMETByDay(store: reader.store, deviceId: reader.activeDeviceId,
                                                 fromDay: fromDay, toDay: toDay)
        }
        func refreshWhoopEnergyModel(days: Int, profile: UserProfile) async -> Bool {
            let inputs = EnergyModelRefresh.Inputs(
                dailyRows: self.days, manualVO2: settings.manualEntry,
                activityLevelOverride: JurcaFitness.ActivityLevel(rawValue: settings.activityLevelOverride),
                calibrationEnabled: settings.energyCalibration, refreshMaxDays: Self.energyRefreshMaxDays,
                dismissedDetectedSpans: settings.dismissedWorkoutSpans, latestPeakMET: latestPeakMET)
            let outcome = await EnergyModelRefresh.perform(reader: reader, days: days, profile: profile, now: Date(),
                                                           inputs: inputs, stepCache: stepCache)
            latestPeakMET = outcome.latestPeakMET
            return outcome.ok
        }
        static let energyRefreshMaxDays = 120
        static let energyHistoryModelKey = "energy.historyModelVersion"
        func noteEnergyInputsRederived(dayStartTs: Int) async {
            await EnergyCorrections.noteInputsRederived(store: reader.store, dayStartTs: dayStartTs)
        }
        func ensureEnergyHistoryCurrent(profile: UserProfile, waitIfRunning: Bool) async {
            let current = WhoopDailyEnergyEstimate.modelVersion
            guard host.storedString(Self.energyHistoryModelKey) != current else { return }
            if await refreshWhoopEnergyModel(days: Self.energyRefreshMaxDays, profile: profile) {
                host.store(current, forKey: Self.energyHistoryModelKey)
            }
        }
        func correctLegacyWorkoutEnergy(profile base: UserProfile) async throws -> Int? {
            try await EnergyCorrections.correctLegacyWorkoutEnergy(reader: reader, profile: base)
        }
    }

    @MainActor
    private final class ProfileSource: AnalysisProfileSource {
        let p: Profile
        let store: WhoopStore
        var basalFormula = BmrFormulaLog.decode("").current
        init(_ p: Profile, store: WhoopStore) {
            self.p = p
            self.store = store
            stepsCalibrationCoefficient = p.stepsCalibrationCoefficient
            stepsCalibrationSampleDays = p.stepsCalibrationSampleDays
            stepsCalibrationConfidence = p.stepsCalibrationConfidence
            stepsCalibrationManual = p.stepsCalibrationManual
            stepsHasBankedMotion = p.stepsHasBankedMotion
        }
        var age: Int { p.age }
        var sex: String { p.sex }
        var weightKg: Double { p.weightKg }
        var heightCm: Double { p.heightCm }
        var waistCm: Double { p.waistCm }
        var hrMaxOverride: Int { p.hrMaxOverride }
        /// The setting, the level the core's last pass measured, else Gellish, through the one resolver
        /// (`CoreAnalysis.passHRmax`), as `ProfileStore.hrMax` on Apple.
        var hrMax: Int { passHRmax(overrideBpm: p.hrMaxOverride, age: p.age, store: store).wholeBpm }
        var stepTicksPerStep: Double { p.stepTicksPerStep }
        var stepsManualOverride: Double? { p.stepsManualCoefficient > 0 ? p.stepsManualCoefficient : nil }
        var stepsCalibrationCoefficient: Double
        var stepsCalibrationSampleDays: Int
        var stepsCalibrationConfidence: Double
        var stepsCalibrationManual: Bool
        var stepsHasBankedMotion: Bool
        func analyticsProfile() -> UserProfile {
            // Same formula selection as Repository.analyticsProfile; the generic UserProfile default
            // is retained for other callers and must not substitute for the Energy Plan's selection.
            UserProfile(weightKg: p.weightKg, heightCm: p.heightCm, age: Double(p.age), sex: p.sex,
                        maxHR: Double(hrMax), basalFormula: basalFormula)
        }
        func enteredVO2max() -> (day: String, value: Double)? { manual }
        var manual: (day: String, value: Double)?
    }

    /// The HRmax yardstick the daily pass scores a day against: the wearer's own setting, then the level
    /// the core's last pass measured (persisted in SQLite `coreHostState`), then Gellish (`MaxHeartRate`).
    @MainActor
    public static func passHRmax(overrideBpm: Int, age: Int, store: WhoopStore? = nil) -> MaxHeartRate.Resolved {
        let targetStore = store ?? ShadowSession.storeAndPath?.store
        let storedLevel = targetStore?.coreHostStateString(forKey: MaxHeartRate.measuredLevelKey)
            ?? Host.strings[MaxHeartRate.measuredLevelKey]
        return passHRmax(overrideBpm: overrideBpm, age: age, storedLevel: storedLevel)
    }

    /// The same resolver with the persisted level handed in, so a read off the main actor (Today's live Effort)
    /// resolves the yardstick without a hop behind a running pass.
    public nonisolated static func passHRmax(overrideBpm: Int, age: Int, storedLevel: String?) -> MaxHeartRate.Resolved {
        MaxHeartRate.resolve(overrideBpm: overrideBpm, age: Double(age),
                             measured: MaxHeartRate.Level(stored: storedLevel)?.bpm)
    }

    /// Reset in-memory host caches (for cold-launch simulation in tests).
    @MainActor
    public static func clearInMemoryHostCache() {
        Host.bools = [:]
        Host.strings = [:]
        Host.doubles = [:]
        invalidateRetainedEngine()
    }

    struct Witness: Encodable, Sendable {
        var skippedHrDays = 0, noNightDays = 0, matchedSessions = 0, evaluatedDays = 0
        var scannedDays = 0, reusedDays = 0
        var outcome = "noWrite"
        var writeCommitted = false
    }

    @MainActor
    private final class Host: AnalysisHost {
        var settings: Settings
        let store: WhoopStore
        /// Process-wide mirror used as fallback by `passHRmax(store: nil)`.
        static var bools: [String: Bool] = [:]
        static var strings: [String: String] = [:]
        static var doubles: [String: Double] = [:]
        /// Per-store mirror seeded from `store.coreHostStateAll()` so distinct stores never leak watermarks.
        private var localBools: [String: Bool] = [:]
        private var localStrings: [String: String] = [:]
        private var localDoubles: [String: Double] = [:]
        init(_ settings: Settings, store: WhoopStore) {
            self.settings = settings
            self.store = store
            reloadPersistedState()
        }
        func resetForPass(_ settings: Settings) {
            self.settings = settings
            self.witness = Witness()
            reloadPersistedState()
        }
        private func reloadPersistedState() {
            localBools.removeAll(keepingCapacity: true)
            localStrings.removeAll(keepingCapacity: true)
            localDoubles.removeAll(keepingCapacity: true)
            let persisted = store.coreHostStateAll()
            for (k, v) in persisted {
                localStrings[k] = v
                Self.strings[k] = v
                if v == "1" || v == "true" { localBools[k] = true; Self.bools[k] = true }
                else if v == "0" || v == "false" { localBools[k] = false; Self.bools[k] = false }
                if let d = Double(v) { localDoubles[k] = d; Self.doubles[k] = d }
            }
        }
        func analysisSettings() -> AnalysisSettings { settings.analysisSettings }
        var witness = Witness()
        func diagnostic(_ line: String, domain: TestDomain?) {
            if domain == nil { PassLog.append(line) }
            if line.hasPrefix("re-score: scanned ") {
                let counts = line.split(separator: " ").compactMap { Int($0) }
                if counts.count == 2 { witness.scannedDays = counts[0]; witness.reusedDays = counts[1] }
            } else if line.hasPrefix("sleep day=") {
                if line.contains(" SKIPPED hrSamples=") { witness.skippedHrDays += 1 }
                else if let field = line.range(of: " matched="),
                        let count = Int(line[field.upperBound...].prefix(while: { $0.isNumber })) {
                    witness.matchedSessions += count
                    witness.evaluatedDays += 1
                }
            } else if line.hasPrefix("sleep-detect day="), line.contains(" NO-NIGHT ") {
                witness.noNightDays += 1
            } else if line == "score persistence committed" {
                witness.outcome = "committed"
                witness.writeCommitted = true
            } else if line == "score inputs unavailable" {
                witness.outcome = "inputsUnavailable"
            } else if line == "score persistence failed" {
                witness.outcome = "failed"
                witness.writeCommitted = false
            }
        }
        func storedBool(_ key: String) -> Bool {
            if let v = localBools[key] { return v }
            guard let raw = store.coreHostStateString(forKey: key) else { return false }
            let val = (raw == "1" || raw == "true")
            localBools[key] = val
            Self.bools[key] = val
            return val
        }
        func storedString(_ key: String) -> String? {
            if let v = localStrings[key] { return v }
            let val = store.coreHostStateString(forKey: key)
            if let val { localStrings[key] = val; Self.strings[key] = val }
            return val
        }
        func store(_ value: Bool, forKey key: String) {
            localBools[key] = value
            Self.bools[key] = value
            let encoded = value ? "1" : "0"
            localStrings[key] = encoded
            Self.strings[key] = encoded
            store.setCoreHostState(encoded, forKey: key)
        }
        func store(_ value: String?, forKey key: String) {
            localStrings[key] = value
            Self.strings[key] = value
            store.setCoreHostState(value, forKey: key)
        }
        func store(_ value: Double, forKey key: String) {
            localDoubles[key] = value
            Self.doubles[key] = value
            let encoded = String(value)
            localStrings[key] = encoded
            Self.strings[key] = encoded
            store.setCoreHostState(encoded, forKey: key)
        }
        func passWillStart() -> AnalysisPassTicket {
            Background.passWillWork()
            return AnalysisPassTicket(owedToken: nil, cpuSecondsAtStart: CoreAnalysis.processCPUSeconds(),
                                      assertionExpiriesAtStart: 0)
        }
        func passDidFinish(_ ticket: AnalysisPassTicket, elapsedSeconds: Double) -> AnalysisPassReport {
            let cpu = CoreAnalysis.processCPUSeconds().flatMap { end in ticket.cpuSecondsAtStart.map { end - $0 } }
            return AnalysisPassReport(settled: true,
                                      costLine: CoreAnalysis.passCostLine(cpuSeconds: cpu, elapsedSeconds: elapsedSeconds))
        }
        nonisolated func paceIfBackgrounded(since mark: inout UInt64) async {
            await Background.pace(since: &mark)
        }
        func costReading() -> (cpuSeconds: Double?, batteryPercent: Int?) { (CoreAnalysis.processCPUSeconds(), nil) }
    }
}

extension CoreAnalysis {
    /// CPU seconds this process has used, user plus system, across all threads (Apple:
    /// `RescoreBackgroundScheduler.processCPUSeconds`). Process-wide, so it includes the strap's frames beside a
    /// pass; nil if the kernel refuses the read.
    public static func processCPUSeconds() -> Double? {
        var usage = rusage()
        guard getrusage(RUSAGE_SELF, &usage) == 0 else { return nil }
        func seconds(_ t: timeval) -> Double { Double(t.tv_sec) + Double(t.tv_usec) / 1_000_000 }
        return seconds(usage.ru_utime) + seconds(usage.ru_stime)
    }

    /// What a completed pass cost, in the words of the Apple cost line so the two platforms' logs compare.
    public static func passCostLine(cpuSeconds: Double?, elapsedSeconds: Double) -> String {
        let cpu = cpuSeconds.map { String(format: "%.1fs", max(0, $0)) } ?? "n/a"
        let share = cpuSeconds.flatMap { elapsedSeconds > 0 ? Int((max(0, $0) / elapsedSeconds * 100).rounded()) : nil }
        return "re-score: cost cpu=\(cpu) elapsed=\(String(format: "%.1f", elapsedSeconds))s"
            + " cpuShare=\(share.map { "\($0)%" } ?? "n/a")"
    }

    /// The strap-log lines the daily pass wrote (Apple: `AppAnalysisHost.diagnosticSink`), held until the Android
    /// app collects them with `analysis.passLog`. Bounded, so a client that never collects keeps a few hundred.
    public enum PassLog {
        private final class Buffer: @unchecked Sendable {
            let lock = NSLock()
            var lines: [String] = []
        }
        private static let buffer = Buffer()
        public static let capacity = 400

        public static func append(_ line: String) {
            buffer.lock.withLock {
                buffer.lines.append(line)
                if buffer.lines.count > capacity { buffer.lines.removeFirst(buffer.lines.count - capacity) }
            }
        }

        /// The lines written since the last collection, oldest first; the buffer is empty afterwards.
        public static func drain() -> [String] {
            buffer.lock.withLock {
                defer { buffer.lines.removeAll() }
                return buffer.lines
            }
        }
    }
}
