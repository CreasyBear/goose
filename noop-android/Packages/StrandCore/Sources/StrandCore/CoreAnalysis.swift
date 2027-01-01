import Foundation
#if canImport(Darwin)
import Darwin
#elseif canImport(Android)
import Android
#elseif canImport(Glibc)
import Glibc
#endif
import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// The daily analysis on the core's own store (Android plan D-5, parity plan 1.1): what the Apple apps get from
/// `Repository` and `ProfileStore`, answered by the same shared code (`StrandCore`) over the core's store, with the
/// profile and the wearer's choices handed in by the Android app. Only the screen refreshes and the Apple-only
/// follow-ups (the HealthKit rewrite) have no counterpart.
public enum CoreAnalysis {
    /// The record a pass runs with: the wearer's body, 0 and "" for what nobody entered, and the step calibration.
    /// Read the body through `body`, never field by field.
    public struct Profile: Codable, Sendable, Equatable {
        public var age: Int, sex: String, weightKg: Double, heightCm: Double, hrMaxOverride: Int
        /// The waist the Navy body-fat method reads (AgeLess lean mass), 0 when not entered.
        public var waistCm: Double
        /// The step estimate's calibration, as the Apple `ProfileStore` holds it (AgeLess steps).
        public var stepTicksPerStep: Double, stepsManualCoefficient: Double
        public var stepsCalibrationCoefficient: Double, stepsCalibrationSampleDays: Int
        public var stepsCalibrationConfidence: Double, stepsCalibrationManual: Bool, stepsHasBankedMotion: Bool
        /// How many times the wearer has saved these details through `saveBodyDetails`, nil when they came another
        /// way. The higher number is the newer body, whatever the phone's clock says.
        public var bodyRevision: Int?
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

        /// What this record knows of the body.
        public var body: BodyDetails {
            get {
                isMadeUp ? BodyDetails() : BodyDetails(weightKg: weightKg, heightCm: heightCm, ageYears: age, sex: sex,
                                                       maxHeartRate: hrMaxOverride)
            }
            set {
                weightKg = newValue.weightKg ?? 0; heightCm = newValue.heightCm ?? 0; age = newValue.ageYears ?? 0
                sex = newValue.sex ?? ""; hrMaxOverride = newValue.maxHeartRate ?? 0
            }
        }

        /// The person iPhones stored by themselves before recipe 36, whom nobody entered: 30 years, 70 kg, 175 cm,
        /// no sex, no maximum. Exactly that record, and only while the wearer has not saved it as theirs.
        private var isMadeUp: Bool {
            bodyRevision == nil && age == 30 && weightKg == 70 && heightCm == 175 && sex.isEmpty && hrMaxOverride == 0
        }

        /// This record with a made-up body taken out of it.
        var asEntered: Profile {
            var copy = self
            copy.body = body
            return copy
        }

        /// The record of a store that holds none.
        static let empty = Profile(age: 0, sex: "", weightKg: 0, heightCm: 0, hrMaxOverride: 0)
    }

    /// The wearer's analysis choices as the Android app holds them (the same keys the Apple `AppAnalysisHost` reads):
    /// the sleep stager, the wake check, the nightly HRV window, the day start and the two Lab
    /// passes, AgeLess and the daily rhythm. `standard` is what an install that never touched them gets on either
    /// platform.
    public struct Settings: Codable, Sendable, Equatable {
        private enum CodingKeys: String, CodingKey {
            case effortBanister, motionAwareWake, deepHrvWindow, sleepStagerMethod, dayCycleMode, healthspan, rhythmAge
            case dismissedSleepSpans, dismissedWorkoutSpans, manualVO2max, manualVO2maxDay, manualVO2maxWeightKg
            case activityLevelOverride, energyCalibration, basalFormula, hrvBaselineEpoch, recoveryBaselineEpoch
            case spo2CandidateDisplay, effortStrengthBonus, hrMaxNeverManual
        }
        /// The Android Banister switch, ignored by the core since #2438; retained for the legacy JNI ABI.
        public var effortBanister: Bool, motionAwareWake: Bool, deepHrvWindow: Bool
        public var sleepStagerMethod: SleepStager.Method
        /// Android still sends it, and nothing reads it since recipe 40: a day is the one of `GooseDay`.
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
        public var forceHistoryScan = false
        var editRescore = false
        public var permitsReuse: Bool { (historyRescore || rawMutation || afterOffload || backstop || editRescore) && !forceHistoryScan }
        /// `sleepStagerV2` is the switch of the JNI call, from before a phone named the method. Off meant the method that is gone.
        public init(effortBanister: Bool, sleepStagerV2: Bool, motionAwareWake: Bool, deepHrvWindow: Bool,
                    dayCycleMode: String?, healthspan: Bool = false, rhythmAge: Bool = false,
                    dismissedSleepSpans: [String] = [], dismissedWorkoutSpans: [String] = [],
                    manualVO2max: Double = 0, manualVO2maxDay: String = "", manualVO2maxWeightKg: Double = 0,
                    activityLevelOverride: Int = 0, energyCalibration: Bool = false,
                    sleepStagerMethod: SleepStager.Method? = nil) {
            self.effortBanister = effortBanister
            self.sleepStagerMethod = sleepStagerMethod ?? (sleepStagerV2 ? .v2 : .v3)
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
                             sleepStagerMethod: sleepStagerMethod, motionAwareWake: motionAwareWake,
                             deepHrvWindow: deepHrvWindow, rhythmAge: rhythmAge, healthspan: healthspan,
                             hrvBaselineEpoch: hrvBaselineEpoch, recoveryBaselineEpoch: recoveryBaselineEpoch,
                             traces: [], effortStrengthBonus: effortStrengthBonus,
                             hrMaxNeverManual: hrMaxNeverManual)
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
        if let raw = o["sleepStagerMethod"] as? String { settings.sleepStagerMethod = .stored(raw) }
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
    private static let lastSettingsKey = "core.analysis.lastSettings"

    private static func saveLastSettings(_ settings: Settings, in store: WhoopStore) {
        // That this pass looks at every day is no setting of the user. The edit of a night goes by these, and somebody waits for it.
        var settings = settings
        (settings.historyRescore, settings.forceHistoryScan) = (false, false)
        guard let encoded = try? JSONEncoder().encode(settings) else { return }
        store.setCoreHostState(String(decoding: encoded, as: UTF8.self), forKey: lastSettingsKey)
    }

    public enum SessionHooks: Sendable {
        private final class Box: @unchecked Sendable {
            let lock = NSLock()
            var registeredWhoopIds: @Sendable () -> [String] = { [] }
            var recordWitness: @MainActor @Sendable (Witness, WhoopStore, String) -> Void = { _, _, _ in }
            var activeStore: @MainActor @Sendable () -> WhoopStore? = { nil }
        }

        private static let box = Box()

        public static func configure(
            registeredWhoopIds: @escaping @Sendable () -> [String],
            recordWitness: @escaping @MainActor @Sendable (Witness, WhoopStore, String) -> Void,
            activeStore: @escaping @MainActor @Sendable () -> WhoopStore?
        ) {
            box.lock.withLock {
                box.registeredWhoopIds = registeredWhoopIds
                box.recordWitness = recordWitness
                box.activeStore = activeStore
            }
        }

        static func currentRegisteredWhoopIds() -> [String] {
            box.lock.withLock { box.registeredWhoopIds }()
        }

        @MainActor static func record(_ witness: Witness, store: WhoopStore, deviceId: String) {
            let handler = box.lock.withLock { box.recordWitness }
            handler(witness, store, deviceId)
        }

        @MainActor static func currentActiveStore() -> WhoopStore? {
            let provider = box.lock.withLock { box.activeStore }
            return provider()
        }
    }

    public static func loadLastSettings(from store: WhoopStore) -> Settings {
        guard let json = store.coreHostStateString(forKey: lastSettingsKey),
              let settings = try? JSONDecoder().decode(Settings.self, from: Data(json.utf8)) else { return .standard }
        return settings
    }

    public static func editSettings(from store: WhoopStore, settings: Settings? = nil) -> Settings {
        var settings = settings ?? loadLastSettings(from: store)
        settings.rawMutation = false
        settings.afterOffload = false
        settings.backstop = false
        settings.editRescore = true
        return settings
    }

    /// Collect all WHOOP device IDs (explicitly passed, session-registered, DB registry, and canonical "my-whoop")
    /// so `DailyAnalysis` and `StoreReader` always see historical imported baselines alongside the live strap.
    public static func resolvedRegisteredWhoopIds(store: WhoopStore, activeDeviceId: String,
                                                  provided: [String]? = nil) -> [String] {
        var candidates: [String] = []
        candidates.append(contentsOf: provided ?? [])
        candidates.append(contentsOf: SessionHooks.currentRegisteredWhoopIds())
        if let devices = try? store.deviceRegistry.all() {
            for d in devices where d.brand.caseInsensitiveCompare("WHOOP") == .orderedSame {
                candidates.append(d.id)
            }
        }
        return StoreReader.resolveSourceIDs(
            for: .raw,
            activeDeviceId: activeDeviceId,
            registeredWhoopIds: candidates
        ).map(\.value)
    }

    // MARK: The wearer's body
    //
    // One record in the store (`lastProfileKey`), one way in (`saveBodyDetails`), one way out (`bodyDetails`). A pass
    // also writes the record it ran with, so both writes are a read and a write in one transaction, and a pass that
    // was started with an older body never puts it back over the one the wearer has saved since.

    /// What the wearer has entered about their body. Never a stand-in: what is missing is nil.
    public static func bodyDetails(from store: WhoopStore) -> BodyDetails {
        (try? bodyDetailsChecked(from: store)) ?? BodyDetails()
    }

    /// `bodyDetails`, throwing when the store could not be read, so "nothing entered" is never said of a failed read.
    public static func bodyDetailsChecked(from store: WhoopStore) throws -> BodyDetails {
        try store.getThrowing(lastProfileKey).flatMap(decodeProfile)?.body ?? BodyDetails()
    }

    /// Stores what the wearer entered; a detail left out is cleared. The next pass scores with it. The phone's own
    /// page should call `saveBodyDetailsChecked`, which says when it could not be stored.
    public static func saveBodyDetails(_ details: BodyDetails, to store: WhoopStore) {
        try? saveBodyDetailsChecked(details, to: store)
    }

    /// `saveBodyDetails`, throwing when nothing was stored. Saving the same details twice changes nothing.
    ///
    /// The first time a detail that was missing is filled in, the stored days are owed a scoring with it, however old
    /// they are: they were scored without. The next passes do that (`bodyRescoreOwedKey`, `historyRebuild`).
    public static func saveBodyDetailsChecked(_ details: BodyDetails, to store: WhoopStore) throws {
        try store.mutateHostStateKeySync(key: lastProfileKey) { current, setExtra in
            var record = current.flatMap(decodeProfile) ?? .empty
            let before = record.body
            record.body = details
            guard record.body != before || record.bodyRevision == nil else { return (nil, ()) }
            record.bodyRevision = (record.bodyRevision ?? 0) + 1
            let encoded = try encodeProfile(record)
            if !Set(before.missing).isSubset(of: details.missing) {
                try setExtra(bodyRescoreOwedKey, String(record.bodyRevision ?? 0))
            }
            return (encoded, ())
        }
    }

    /// Set when stored days rest on a body with a detail missing that has since been entered, until the rebuild of the
    /// history has been told. Its value is the revision that filled it in.
    private static let bodyRescoreOwedKey = "core.analysis.bodyRescoreOwed"

    /// Starts the rebuild of the history over when the wearer has filled in a detail: days, weeks, zones and energy all
    /// rest on it. The mark goes last, and only the one that was read, so a stop in between or a newer detail starts
    /// it over again.
    private static func oweRebuildForNewBody(in store: WhoopStore) async throws {
        guard let owed = try store.getThrowing(bodyRescoreOwedKey) else { return }
        let stored = try await AnalysisRecipe.anchoredVersion(store)
        try await store.setCursor(AnalysisRecipe.rebuildCursor, 0)
        try await store.setCursor(AnalysisRecipe.rebuildDaysCursor, 0)
        try await store.setCursor(AnalysisRecipe.rebuildWorkoutsCursor, 0)
        try await store.setCursor(AnalysisRecipe.cursor, min(stored, AnalysisRecipe.currentVersion - 1))
        try await store.acknowledgeBodyRescoreRebuild(
            owedHostKey: bodyRescoreOwedKey,
            expectedOwed: owed,
            dayPublishedCursorPrefix: DailyAnalysis.dayPublishedCursorPrefix
        )
    }

    /// The profile a pass scores with, written down as the last one: the one handed in, with a made-up body taken
    /// out, unless the wearer has saved a newer body since it was read.
    private static func recordProfile(_ given: Profile, in store: WhoopStore) -> Profile {
        let given = given.asEntered
        let recorded = try? store.mutateHostStateKeySync(key: lastProfileKey) { current, _ in
            var next = given
            if let stored = current.flatMap(decodeProfile),
               (stored.bodyRevision ?? 0) > (given.bodyRevision ?? 0) {
                next.body = stored.body
                next.bodyRevision = stored.bodyRevision
            }
            return (try encodeProfile(next), next)
        }
        return recorded ?? given
    }

    public static func loadLastProfile(from store: WhoopStore) -> Profile {
        store.coreHostStateString(forKey: lastProfileKey).flatMap(decodeProfile) ?? .empty
    }

    private static func encodeProfile(_ profile: Profile) throws -> String {
        String(decoding: try JSONEncoder().encode(profile), as: UTF8.self)
    }

    /// A stored record, also one older builds wrote without the step calibration. What it does not hold is missing.
    private static func decodeProfile(_ json: String) -> Profile? {
        let data = Data(json.utf8)
        if let profile = try? JSONDecoder().decode(Profile.self, from: data) { return profile.asEntered }
        guard let o = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        func number(_ key: String) -> NSNumber? { o[key] as? NSNumber }
        return Profile(age: number("age")?.intValue ?? 0, sex: o["sex"] as? String ?? "",
                       weightKg: number("weightKg")?.doubleValue ?? 0, heightCm: number("heightCm")?.doubleValue ?? 0,
                       hrMaxOverride: number("hrMaxOverride")?.intValue ?? 0,
                       waistCm: number("waistCm")?.doubleValue ?? 0).asEntered
    }

    /// Snapshot of retained `DailyAnalysis` / `DayActivityWorker` reuse and invalidations.
    public struct RetainedEngineStats: Sendable, Equatable {
        public let hitCount: Int
        public let missCount: Int
        public let invalidationCount: Int
        public let lastPassReusedEngine: Bool
        public let activityStats: DayActivityWorker.CacheStats?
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

    /// Release the retained `DailyAnalysis` and its in-memory `DayActivityWorker` cache
    /// (called on device switch, session stop, or host-cache reset).
    @MainActor
    public static func invalidateRetainedEngine() {
        if let previous = retainedEngine {
            retainedInvalidationCount += 1
            retainedEngine = nil
            let worker = previous.engine.dayActivityWorker
            Task { await worker.invalidateCache() }
        }
    }

    /// Inspect retained engine reuse counters and current `DayActivityWorker` cache stats.
    @MainActor
    public static func retainedEngineStats() async -> RetainedEngineStats {
        let activityStats: DayActivityWorker.CacheStats?
        if let worker = retainedEngine?.engine.dayActivityWorker {
            activityStats = await worker.cacheStats()
        } else {
            activityStats = nil
        }
        return RetainedEngineStats(
            hitCount: retainedHitCount,
            missCount: retainedMissCount,
            invalidationCount: retainedInvalidationCount,
            lastPassReusedEngine: lastPassReusedEngine,
            activityStats: activityStats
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

    public struct PassOutcome: Sendable {
        public enum Completion: Sendable, Equatable {
            case scored(namespace: String)
            case noScores
            case incomplete
        }

        public let today: Today?
        public let completion: Completion
        // Keep the legacy commit signal for the shared edit and shadow-session callers.
        public let committed: Bool
        /// Older days still wait to be worked out again (`historyRebuild`). Another pass goes on with it, also one that
        /// finds nothing new (`Settings.backstop`).
        public var rebuildOwed = false
    }

    @MainActor
    public static func runWithOutcome(store: WhoopStore, deviceId: String, profile: Profile, settings: Settings = .standard,
                                      days: Int = 21, registeredWhoopIds: [String]? = nil) async -> PassOutcome {
        let profile = recordProfile(profile, in: store)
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
        if !effectiveSettings.editRescore { saveLastSettings(effectiveSettings, in: store) }
        let allWhoopIds = resolvedRegisteredWhoopIds(store: store, activeDeviceId: deviceId,
                                                     provided: registeredWhoopIds)
        let workoutTombstones: [String]
        do {
            workoutTombstones = try await SleepAnalysisInputs.workoutDismissals(
                store: store, deviceIds: allWhoopIds)
        } catch {
            return PassOutcome(today: nil, completion: .incomplete, committed: false)
        }
        effectiveSettings.dismissedWorkoutSpans = Set(effectiveSettings.dismissedWorkoutSpans)
            .union(workoutTombstones).sorted()
        // A forced full rescore (`full = true`, where `allowDayReuse == false`) invalidates any retained
        // DayActivityWorker cache before running, then populates and retains a fresh engine for
        // subsequent incremental passes.
        let isFullReset = !effectiveSettings.permitsReuse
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
                let worker = previous.engine.dayActivityWorker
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
        // Which recipe the stored scores were made with, before this pass adds its own. Without an answer nothing is
        // written down and the next pass asks again.
        do {
            _ = try await AnalysisRecipe.anchoredVersion(store)
            try await oweRebuildForNewBody(in: store)
        } catch {
            host.diagnostic("rebuild: could not read what is owed, \(error.localizedDescription)", domain: nil)
        }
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
            let journal = (try? await StoreReader.wearer(of: deviceId, in: store, known: allWhoopIds)
                .computedSeriesChecked(key: DailyAnalysis.hrmaxEffectiveKey, from: "0000-01-01", to: "9999-12-31")) ?? []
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
        } else if effectiveSettings.editRescore {
            await engine.analyzeRecent(maxDays: days, allowDayReuse: true, triggerLabel: "edit")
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
        SessionHooks.record(host.witness, store: store, deviceId: deviceId)
        guard !["failed", "inputsUnavailable"].contains(host.witness.outcome) else {
            return PassOutcome(today: nil, completion: .incomplete, committed: false)
        }
        let completion: PassOutcome.Completion
        if !host.witness.finishedPass || Task.isCancelled {
            completion = .incomplete
        } else if host.witness.writeCommitted {
            completion = .scored(namespace: deviceId + "-noop")
        } else {
            completion = .noScores
        }
        // Marked only once the recipe pass committed (a pass that returned early or was cancelled retries), or when the
        // store was read and held no older day; never on a cancelled pass.
        if recipeChecked && !Task.isCancelled && (!needsRecipeRescore || host.witness.writeCommitted) {
            store.setCoreHostState(StrainScorer.effortRecipeId, forKey: DailyAnalysis.strainRecipeKey)
        }
        // What this pass did is settled here; the slice of the rebuild below is no part of its answer.
        let committed = host.witness.writeCommitted
        // Someone who edits a night waits for the answer. What was burned goes on with the next pass then.
        if !effectiveSettings.editRescore, !Task.isCancelled {
            await entry.services.refreshOwedEnergy(profile: entry.source.analyticsProfile())
        }
        var rebuildOwed = false
        // Someone who edits a night waits for the answer, so that pass does no slice.
        if effectiveSettings.editRescore || Task.isCancelled || !rebuilds(for: deviceId, in: store) {
            let activeComputedId = entry.services.reader.sourceIDs(for: .computed).first?.value
            rebuildOwed = ((try? await historyRebuild(in: store, computedId: activeComputedId)) ?? HistoryRebuild.settled).state
                != HistoryRebuild.State.none
        } else {
            RunningRebuilds.shared.began(store)
            let rebuildDeadline = rebuildBudgetSeconds.isFinite
                ? ProcessInfo.processInfo.systemUptime + max(0, rebuildBudgetSeconds)
                : .infinity
            rebuildOwed = await !engine.prepareAnalysisRecipe(budgetSeconds: rebuildBudgetSeconds,
                                                              until: rebuildDeadline)
            RunningRebuilds.shared.ended(store)
        }
        let today = StoreReader.localDayKey(Date())
        guard let row = try? await store.dailyMetrics(deviceId: deviceId + "-noop", from: today, to: today).first
        else { return PassOutcome(today: nil, completion: completion, committed: committed, rebuildOwed: rebuildOwed) }
        return PassOutcome(today: Today(day: row.day, charge: row.recovery, effort: row.strain, sleepMinutes: row.totalSleepMin,
                                        restingHr: row.restingHr, hrv: row.avgHrv),
                           completion: completion, committed: committed, rebuildOwed: rebuildOwed)
    }

    // MARK: The rebuild of the history

    /// How long a pass goes on with the rebuild of the history before it answers. The piece in hand is finished, so it
    /// can take a minute or two longer on a phone with much raw data.
    @MainActor static var rebuildBudgetSeconds: TimeInterval = 45

    /// Whether the history is being worked out again, and how far that is, for every page that shows a stored score.
    public struct HistoryRebuild: Codable, Equatable, Sendable {
        public enum State: String, Codable, Sendable {
            /// Every stored score is of this build.
            case none
            /// Older days still have scores of an older build, or have none yet. The next pass goes on with it.
            case owed
            /// A pass is working on it now.
            case running
        }
        public var state: State
        /// Days scored again so far, back from today, and how many there are with raw data to score from.
        public var daysDone: Int
        public var daysTotal: Int
        /// The first day that is worked out again already. An older day waits, so "being worked out again" is true of
        /// it and "none" is not. nil while no day is done.
        public var doneFrom: String?
        /// 0 to 1 of the whole work: the days are 0.8 of it, the weeks, the workouts and the energy the rest.
        public var fraction: Double

        static let settled = HistoryRebuild(state: State.none, daysDone: 0, daysTotal: 0, doneFrom: nil, fraction: 1)
    }

    /// The one answer to "is the history being worked out again?". Reads only. Throws when it could not be read.
    public static func historyRebuild(in store: WhoopStore, computedId: String? = nil) async throws -> HistoryRebuild {
        let target = AnalysisRecipe.currentVersion
        var stored = try await store.cursor(AnalysisRecipe.cursor)
        if stored == nil { stored = AnalysisRecipe.adoptableLegacy(try await store.cursor(AnalysisRecipe.legacyCursor)) }
        let newBody = try store.getThrowing(bodyRescoreOwedKey) != nil
        if !newBody {
            if let stored, stored >= target { return .settled }
            if stored == nil, try await !AnalysisRecipe.holdsScores(store) { return .settled }
        }
        let today = StoreReader.localDayKey(Date())
        let earliest = try await store.earliestHeartRateSampleTs()
            .map { StoreReader.localDayKey(Date(timeIntervalSince1970: TimeInterval($0))) }
        let total = AnalysisRecipe.rebuildDays(earliestRawDay: earliest, today: today)
        let step = AnalysisRecipe.firstOwedStep(
            target: target, storedPosition: newBody ? nil : try await store.cursor(AnalysisRecipe.rebuildCursor))
        let days = AnalysisRecipe.RebuildStep.dailyHistory.rawValue, last = AnalysisRecipe.RebuildStep.allCases.count - 1
        let done: Int, fraction: Double
        if let step, step.rawValue <= days {
            if newBody || step.rawValue < days {
                done = 0
            } else {
                let preferredComputedId: String?
                if let computedId {
                    preferredComputedId = computedId
                } else if let active = try store.deviceRegistry.activeDeviceId() {
                    preferredComputedId = StoreReader.resolveSourceIDs(
                        for: .computed, activeDeviceId: active, registeredWhoopIds: []
                    ).first?.value
                } else {
                    preferredComputedId = nil
                }
                done = min(total, try await DailyAnalysis.verifiedContiguousRebuildDays(
                    in: store,
                    computedId: computedId,
                    preferredComputedId: preferredComputedId,
                    target: target,
                    today: today,
                    maxDays: total
                ))
            }
            fraction = 0.8 * Double(done) / Double(max(total, 1))
        } else {
            done = total
            fraction = 0.8 + 0.2 * Double((step?.rawValue ?? last + 1) - days - 1) / Double(last - days)
        }
        return HistoryRebuild(state: RunningRebuilds.shared.contains(store) ? .running : .owed, daysDone: done,
                              daysTotal: total, doneFrom: done > 0 ? HealthspanWindow.dayKey(today, plus: 1 - done) : nil,
                              fraction: fraction)
    }

    // MARK: The days no pass has been over

    /// The days between `from` and `to` that have heart rate from the strap and that no pass has been over. Goose's own
    /// scores of such a day are still to come, so what a page shows for it, an imported score or none, can change. A pass
    /// writes a row for each day it reads, also when it found nothing to score, so a day with a row is not one of these.
    ///
    /// Only a day that a pass will come to is named, or a page would say "being worked out" for good: within the 21 days
    /// of a pass, or the days of a rebuild that is owed; from the strap that the pass scores the day from; with as much
    /// heart rate as it needs (`minHrSamples`); and with a reading in the day itself, because the evening before alone
    /// starts no pass. Reads only. Throws when it could not be read.
    public static func daysToWorkOut(from: String, to: String, reader: StoreReader,
                                     now: Date = Date()) async throws -> Set<String> {
        let store = reader.store, today = StoreReader.localDayKey(now)
        let standard = AnalysisRecipe.rebuildDays(earliestRawDay: nil, today: today)
        var done: Set<String> = []
        for id in reader.sourceIDs(for: .computed) {
            done.formUnion(try await store.dailyMetrics(deviceId: id.value, from: from, to: to).map(\.day))
        }
        func open(_ ago: Range<Int>) -> [String] {
            ago.map { HealthspanWindow.dayKey(today, plus: -$0) }.filter { from <= $0 && $0 <= to && !done.contains($0) }
        }
        var days = open(0..<standard)
        if from <= HealthspanWindow.dayKey(today, plus: -standard) {
            let rebuild = try await historyRebuild(
                in: store,
                computedId: reader.sourceIDs(for: .computed).first?.value
            )
            days += open(standard..<max(standard, rebuild.daysTotal))
        }
        guard !days.isEmpty else { return [] }
        let registry = store.deviceRegistry
        let devices = try registry.all(), active = try registry.activeDeviceId() ?? reader.activeDeviceId
        var waiting: Set<String> = []
        for day in days {
            guard let hours = DailyAnalysis.sleepReadWindow(forDay: day, now: Int(now.timeIntervalSince1970)) else { continue }
            let owner = await DailyAnalysis.resolveDayOwner(
                day: day, from: hours.from, to: hours.to, store: store, devices: devices, activeId: active,
                registry: registry, fallbackDeviceId: reader.activeDeviceId)
            let inTheDay = try await store.hrSamples(deviceId: owner, from: hours.from + StreamReadCap.lookbackSeconds,
                                                     to: hours.to, limit: 1)
            guard !inTheDay.isEmpty else { continue }
            let enough = try await store.hrSamples(deviceId: owner, from: hours.from, to: hours.to,
                                                   limit: DailyAnalysis.minHrSamples)
            if enough.count == DailyAnalysis.minHrSamples { waiting.insert(day) }
        }
        return waiting
    }

    /// The rebuild scores every day with raw heart rate under one id, the active strap's. A pass for another strap leaves
    /// it to that one's.
    private static func rebuilds(for deviceId: String, in store: WhoopStore) -> Bool {
        guard let active = (try? store.deviceRegistry.activeDeviceId()) ?? nil else { return true }
        return active == deviceId || active == MetricResolver.whoopSource
    }

    /// The stores whose history is being worked on in this process.
    private final class RunningRebuilds: @unchecked Sendable {
        static let shared = RunningRebuilds()
        private let lock = NSLock()
        private var counts: [ObjectIdentifier: Int] = [:]
        func began(_ store: WhoopStore) { lock.withLock { counts[ObjectIdentifier(store), default: 0] += 1 } }
        func ended(_ store: WhoopStore) { lock.withLock { counts[ObjectIdentifier(store), default: 1] -= 1 } }
        func contains(_ store: WhoopStore) -> Bool { lock.withLock { (counts[ObjectIdentifier(store)] ?? 0) > 0 } }
    }

    public static func rescoreEditDays(day: String, minimumDays: Int = 21) -> Int {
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
                                        profile: Profile? = nil, settings: Settings? = nil) async -> Bool {
        let effectiveDays = rescoreEditDays(day: day, minimumDays: days)
        let settings = editSettings(from: store, settings: settings)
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

        /// The maximum heart rate in force, nil when there is none.
        private var maxHR: Double? { profile().maxHR }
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
            // 0 is "no maximum" to the fill: average and peak are still filed, Effort is not.
            try await WorkoutHeartRateFills.fillRecorded(reader: reader, from: from, to: to, maxHR: maxHR ?? 0,
                                                         sex: sex).filled
        }
        func fillAppleWorkoutHeartRate(from: Int, to: Int) async throws -> Int {
            try await WorkoutHeartRateFills.fillApple(reader: reader, from: from, to: to, maxHR: maxHR ?? 0,
                                                      sex: sex).filled
        }

        // MARK: Sleep (Apple: Repository.selfHealEditedStages, dismissedSleepWindows)

        func selfHealEditedStages(from windowStart: Int, to windowEnd: Int, unchangedDays: Set<String>,
                                  tzOffsetSeconds: Int) async -> [CachedSleepSession] {
            let orderedIds = reader.sourceIDs(for: .computed) + reader.sourceIDs(for: .raw)
            var edited: [CachedSleepSession] = []
            var seenStarts = Set<Int>()
            for id in orderedIds {
                let rows = ((try? await reader.store.sleepSessions(deviceId: id.value, from: windowStart, to: windowEnd,
                                                                   limit: 100_000)) ?? []).filter(\.userEdited)
                for r in rows where seenStarts.insert(r.startTs).inserted {
                    edited.append(r)
                }
            }
            return edited
        }
        var sleepAnalysisDeviceIds: [String] { reader.sourceIDs(for: .raw).map(\.value) }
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
            // Read before the work: what is noted while it runs stays owed.
            let owed = try? await reader.store.cursor(EnergyCorrections.rederivedFromCursor)
            let inputs = EnergyModelRefresh.Inputs(
                dailyRows: self.days, manualVO2: settings.manualEntry,
                activityLevelOverride: JurcaFitness.ActivityLevel(rawValue: settings.activityLevelOverride),
                calibrationEnabled: settings.energyCalibration, refreshMaxDays: Self.energyRefreshMaxDays,
                dismissedDetectedSpans: settings.dismissedWorkoutSpans, latestPeakMET: latestPeakMET)
            let outcome = await EnergyModelRefresh.perform(reader: reader, days: days, profile: profile, now: Date(),
                                                           inputs: inputs, stepCache: stepCache)
            latestPeakMET = outcome.latestPeakMET
            if outcome.ok, let owed, min(EnergyCorrections.daysOwed(since: owed), Self.energyRefreshMaxDays) <= days {
                try? await reader.store.removeCursor(EnergyCorrections.rederivedFromCursor, ifEqualTo: owed)
            }
            return outcome.ok
        }
        /// Prices the days again that a pass has read again, today with them. What is not done stays owed, and the next pass goes on.
        func refreshOwedEnergy(profile: UserProfile) async {
            guard let owed = try? await reader.store.cursor(EnergyCorrections.rederivedFromCursor) else { return }
            _ = await refreshWhoopEnergyModel(days: min(EnergyCorrections.daysOwed(since: owed), Self.energyRefreshMaxDays),
                                              profile: profile)
        }
        static let energyRefreshMaxDays = 120
        func noteEnergyInputsRederived(midnight: Int) async {
            await EnergyCorrections.noteInputsRederived(store: reader.store, midnight: midnight)
        }
        func workOutStoredEnergyAgain(target: Int, until deadline: TimeInterval) async throws -> Bool {
            try await EnergyCorrections.workOutStoredEnergyAgain(reader: reader, target: target, until: deadline)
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
        /// (`CoreAnalysis.passHRmax`). 0 when there is none.
        var hrMax: Int { passHRmax(overrideBpm: p.hrMaxOverride, age: p.age, store: store).wholeBpm }
        var stepTicksPerStep: Double { p.stepTicksPerStep }
        var stepsManualOverride: Double? { p.stepsManualCoefficient > 0 ? p.stepsManualCoefficient : nil }
        var stepsCalibrationCoefficient: Double
        var stepsCalibrationSampleDays: Int
        var stepsCalibrationConfidence: Double
        var stepsCalibrationManual: Bool
        var stepsHasBankedMotion: Bool
        func analyticsProfile() -> UserProfile {
            // The Energy Plan's formula, on a whole body. What was assumed for it is read again by whoever shows an
            // energy figure (`bodyDetails(from:).forEnergy`); nothing of it is stored.
            body.forEnergy(basalFormula: basalFormula, maxHR: hrMax > 0 ? Double(hrMax) : nil).profile
        }
        func enteredVO2max() -> (day: String, value: Double)? { manual }
        var manual: (day: String, value: Double)?
    }

    /// The HRmax yardstick the daily pass scores a day against: the wearer's own setting, then the level
    /// the core's last pass measured (persisted in SQLite `coreHostState`), then Gellish (`MaxHeartRate`). With none
    /// of these it is missing (`.missing`, no `bpm`). With a store only what that store holds counts: the value kept for
    /// the process can be of another person's store.
    @MainActor
    public static func passHRmax(overrideBpm: Int, age: Int, store: WhoopStore? = nil) -> MaxHeartRate.Resolved {
        let targetStore = store ?? SessionHooks.currentActiveStore()
        return passHRmax(overrideBpm: overrideBpm, age: age,
                         storedLevel: targetStore == nil ? Host.strings[MaxHeartRate.measuredLevelKey]
                             : targetStore?.coreHostStateString(forKey: MaxHeartRate.measuredLevelKey))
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

    public struct Witness: Encodable, Sendable {
        public var skippedHrDays = 0, noNightDays = 0, matchedSessions = 0, evaluatedDays = 0
        public var scannedDays = 0, reusedDays = 0
        public var outcome = "noWrite"
        public var writeCommitted = false
        public var finishedPass = false

        public init() {}

        private enum CodingKeys: String, CodingKey {
            case skippedHrDays, noNightDays, matchedSessions, evaluatedDays, scannedDays, reusedDays, outcome, writeCommitted
        }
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
            isBehind = false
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
            } else if line.hasPrefix("re-score: done — scored ") {
                // Emitted only after the shared pass has completed its sleep, fingerprint and tail phases.
                witness.finishedPass = true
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
        /// Set when a value of this pass was not written. The next pass then goes over everything again and writes it: without the
        /// watermark no pass takes what is there for finished.
        private var isBehind = false
        private func keep(_ value: String?, forKey key: String) {
            let value = isBehind && key == DailyAnalysis.analyzeWatermarkKey ? nil : value
            do {
                if let value { try store.setThrowing(key, value: value) } else { _ = try store.deleteThrowing(key) }
            } catch {
                isBehind = true
                PassLog.append("analysis: \(key) was not kept: \(error)")
            }
        }
        func store(_ value: Bool, forKey key: String) {
            localBools[key] = value
            Self.bools[key] = value
            let encoded = value ? "1" : "0"
            localStrings[key] = encoded
            Self.strings[key] = encoded
            keep(encoded, forKey: key)
        }
        func store(_ value: String?, forKey key: String) {
            localStrings[key] = value
            Self.strings[key] = value
            keep(value, forKey: key)
        }
        func store(_ value: Double, forKey key: String) {
            localDoubles[key] = value
            Self.doubles[key] = value
            let encoded = String(value)
            localStrings[key] = encoded
            Self.strings[key] = encoded
            keep(encoded, forKey: key)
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
