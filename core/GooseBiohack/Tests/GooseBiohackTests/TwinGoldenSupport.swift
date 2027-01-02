import Foundation
@testable import GooseBiohack

// Decoders for the Kotlin-generated `testdata/parity_cases/biohack_twin` fixtures (inputs and Kotlin outputs together).
// Discrete outputs compare exactly; doubles to H7 (`parityClose`); `Float`s by raw bits within 1 ULP.

let twinFixtures = noopAndroidRoot.appendingPathComponent("testdata/parity_cases/biohack_twin")

private let parsedTwinFixtures: [String: Result<OrgJsonObject, FixtureError>] = {
    var out: [String: Result<OrgJsonObject, FixtureError>] = [:]
    for name in ["twin_golden.json", "journal_sailing_golden.json"] {
        out[name] = Result { () throws(FixtureError) -> OrgJsonObject in
            do {
                return try OrgJson.parseObject(String(contentsOf: twinFixtures.appendingPathComponent(name), encoding: .utf8))
            } catch {
                throw FixtureError("\(name): \(error)")
            }
        }
    }
    return out
}()

func twinFixture(_ name: String) throws -> OrgJsonObject {
    guard let r = parsedTwinFixtures[name] else { throw FixtureError("unknown fixture \(name)") }
    return try r.get()
}

func en<E: RawRepresentable>(_ j: OrgJson, _ type: E.Type = E.self) throws -> E where E.RawValue == String {
    guard let e = E(rawValue: try j.string()) else { throw FixtureError("bad \(E.self) \(j)") }
    return e
}

func optEn<E: RawRepresentable>(_ j: OrgJson, _ type: E.Type = E.self) throws -> E? where E.RawValue == String {
    j.isJsonNull ? nil : try en(j, type)
}

extension OrgJson {
    func optionalLong() throws -> Int64? { isJsonNull ? nil : try long() }
    func optionalInt() throws -> Int? { isJsonNull ? nil : try int() }
    func optionalFloatBits() throws -> Float? { isJsonNull ? nil : try floatBits() }
    /// `[[a, b], ...]` as pairs.
    func pairs() throws -> [(OrgJson, OrgJson)] { try array().map { let p = try $0.array(); return (p[0], p[1]) } }
}

extension OrgJsonObject {
    func optLongV(_ key: String) throws -> Int64? { try v(key).optionalLong() }
    func optIntV(_ key: String) throws -> Int? { try v(key).optionalInt() }
    func e<E: RawRepresentable>(_ key: String, _ type: E.Type = E.self) throws -> E where E.RawValue == String { try en(v(key), type) }
    func optE<E: RawRepresentable>(_ key: String, _ type: E.Type = E.self) throws -> E? where E.RawValue == String {
        try optEn(v(key), type)
    }
}

/// Floats equal by bits (NaN with NaN), or one ULP apart.
func floatClose(_ a: Float, _ b: Float) -> Bool { a.bitPattern == b.bitPattern || withinOneUlp(a, b) }

func floatClose(_ a: Float?, _ b: Float?) -> Bool {
    switch (a, b) {
    case (nil, nil): true
    case let (x?, y?): floatClose(x, y)
    default: false
    }
}

// MARK: - Twin decoders

func twinSnapshot(_ o: OrgJsonObject) throws -> GooseTwinSignalSnapshot {
    let trial: TwinTrialContext? = try o.v("activeTrial").isJsonNull ? nil : {
        let t = try o.obj("activeTrial")
        return TwinTrialContext(trialId: try t.str("trialId"), compoundName: try t.str("compoundName"), state: try t.e("state"),
                                activeDayNumber: try t.int("activeDayNumber"),
                                loggedConfoundersToday: Set(try t.arr("logged").map { try en($0, ConfounderType.self) }))
    }()
    return try GooseTwinSignalSnapshot(
        monotonicElapsedMs: o.long("monotonicElapsedMs"), wallEpochSec: o.long("wallEpochSec"), civilDateIso: o.str("civilDateIso"),
        localMinuteOfDay: o.int("localMinuteOfDay"), plannedBedtimeMinuteOfDay: o.int("plannedBedtimeMinuteOfDay"),
        inSleepWindow: o.bool("inSleepWindow"), wearStatus: o.e("wearStatus"), chargePct: o.optDbl("chargePct"),
        recoveryTier: o.optE("recoveryTier"), hrvRmssdMs: o.optDbl("hrvRmssdMs"), hrvBaseline7dMs: o.optDbl("hrvBaseline7dMs"),
        restingHrBpm: o.optIntV("restingHrBpm"), rhrBaseline7dBpm: o.optDbl("rhrBaseline7dBpm"), sleepMinutes: o.optDbl("sleepMinutes"),
        dayStrain: o.optDbl("dayStrain"), feverFlagged: o.bool("feverFlagged"), liveBpm: o.optIntV("liveBpm"),
        z4ThresholdBpm: o.int("z4ThresholdBpm"), activeWorkoutModality: o.optE("activeWorkoutModality"),
        activeWorkoutZone: o.optIntV("activeWorkoutZone"), breathPacerActive: o.bool("breathPacerActive"),
        lastBreathCompletedEpochSec: o.optLongV("lastBreathCompletedEpochSec"), caffeineActiveNowMg: o.dbl("caffeineActiveNowMg"),
        caffeineAtBedtimeMg: o.dbl("caffeineAtBedtimeMg"), ethanolActiveDuringSleep: o.bool("ethanolActiveDuringSleep"),
        lastMealEpochSec: o.optLongV("lastMealEpochSec"), lastMealKcal: o.optIntV("lastMealKcal"), restModeActive: o.bool("restModeActive"),
        sailingActiveNow: o.bool("sailingActiveNow"),
        verifiedTodayModalities: Set(o.arr("verifiedTodayModalities").map { try en($0, TwinModality.self) }),
        sailingTackCountToday: o.int("sailingTackCountToday"), sailingAcwr: o.optDbl("sailingAcwr"), activeTrial: trial,
        latestFalsifiedTrialId: o.optStr("latestFalsifiedTrialId"), hasUnseenCoachCue: o.bool("hasUnseenCoachCue"),
        voiceRegister: o.e("voiceRegister"), honkTapImpulseId: o.long("honkTapImpulseId"), chimeraSecondary: o.optE("chimeraSecondary"),
        cosmetics: EquippedTwinCosmetics(species: o.e("species"), unlockedGearMask: o.long("gearMask"), pinnedHeadOverride: o.optE("headPin"),
                                         pinnedMountOverride: o.optE("mountPin")))
}

/// Field-by-field differences between a Swift plan and the Kotlin `planJson` (empty when equal).
func planDiff(_ p: TwinRenderPlan, _ e: OrgJsonObject) throws -> [String] {
    var d: [String] = []
    func check(_ name: String, _ ok: Bool, _ actual: Any) { if !ok { d.append("\(name)=\(actual)") } }
    check("state", p.state == (try e.e("state")), p.state)
    check("species", p.species == (try e.e("species")), p.species)
    check("loop", p.loop == (try e.e("loop")), p.loop)
    check("backdrop", p.backdrop == (try e.e("backdrop")), p.backdrop)
    check("framePeriodMs", p.framePeriodMs == (try e.long("framePeriodMs")), p.framePeriodMs)
    var sockets: [SocketSlot: TwinPropId] = [:]
    for (slot, prop) in try e.v("sockets").pairs() { sockets[try en(slot)] = try en(prop) }
    check("sockets", p.sockets == sockets, p.sockets)
    check("eyeOverlay", p.eyeOverlay == (try e.optE("eyeOverlay")), p.eyeOverlay as Any)
    check("stackedProps", p.stackedProps == Set(try e.arr("stackedProps").map { try en($0, TwinPropId.self) }), p.stackedProps)
    check("signalAccent", p.signalAccent == (try e.e("signalAccent")), p.signalAccent)
    check("confounder", p.detectedConfounderToFlag == (try e.optE("confounder")), p.detectedConfounderToFlag as Any)
    check("hasConfounderStack", p.hasConfounderStack == (try e.bool("hasConfounderStack")), p.hasConfounderStack)
    check("piezoCue", p.piezoCueOnTransition == (try e.optE("piezoCue")), p.piezoCueOnTransition as Any)
    check("honkBurstActive", p.honkBurstActive == (try e.bool("honkBurstActive")), p.honkBurstActive)
    check("offWristSignLabel", p.offWristSignLabel == (try e.optStr("offWristSignLabel")), p.offWristSignLabel as Any)
    return d
}

func memoryDiff(_ m: TwinMachineMemory, _ e: [OrgJson]) throws -> [String] {
    let actual: [String] = [m.committedState.rawValue, "\(m.stateEnteredAtMs)", m.committedBackdrop.rawValue, "\(m.z4AboveSinceMs as Any)",
                            "\(m.z4BelowSinceMs as Any)", "\(m.opticalLockSinceMs as Any)", "\(m.caffeinePeakLatch)",
                            "\(m.espressoPropLatch)", "\(m.wiredEyeLatch)", "\(m.lowChargeLoafLatch)", "\(m.postMealLatch)",
                            "\(m.greenWaddleLatch)", "\(m.lastHonkImpulseId)", "\(m.honkStartedAtMs)"]
    let expected: [String] = [try e[0].string(), "\(try e[1].long())", try e[2].string(), "\(try e[3].optionalLong() as Any)",
                              "\(try e[4].optionalLong() as Any)", "\(try e[5].optionalLong() as Any)", "\(try e[6].bool())",
                              "\(try e[7].bool())", "\(try e[8].bool())", "\(try e[9].bool())", "\(try e[10].bool())",
                              "\(try e[11].bool())", "\(try e[12].long())", "\(try e[13].long())"]
    return zip(actual, expected).enumerated().compactMap { i, p in p.0 == p.1 ? nil : "memory[\(i)] \(p.0) vs Kotlin \(p.1)" }
}

func memoryFrom(_ e: [OrgJson]) throws -> TwinMachineMemory {
    TwinMachineMemory(
        committedState: try en(e[0]), stateEnteredAtMs: try e[1].long(), committedBackdrop: try en(e[2]),
        z4AboveSinceMs: try e[3].optionalLong(), z4BelowSinceMs: try e[4].optionalLong(), opticalLockSinceMs: try e[5].optionalLong(),
        caffeinePeakLatch: try e[6].bool(), espressoPropLatch: try e[7].bool(), wiredEyeLatch: try e[8].bool(),
        lowChargeLoafLatch: try e[9].bool(), postMealLatch: try e[10].bool(), greenWaddleLatch: try e[11].bool(),
        lastHonkImpulseId: try e[12].long(), honkStartedAtMs: try e[13].long())
}

func workoutFrom(_ o: OrgJsonObject) throws -> ArchiveWorkoutInput {
    try ArchiveWorkoutInput(
        sport: o.str("sport"), source: o.str("source"), startEpochSec: o.long("start"), endEpochSec: o.long("end"),
        durationSec: o.dbl("durationSec"), avgHr: o.optIntV("avgHr"), maxHr: o.optIntV("maxHr"), strain: o.optDbl("strain"),
        distanceMeters: o.optDbl("distanceMeters"), hasZonesJson: o.bool("hasZonesJson"), hasRoutePolyline: o.bool("hasRoutePolyline"),
        hrSampleCoverage: o.optDbl("hrSampleCoverage"), hrStdDevBpm: o.optDbl("hrStdDevBpm"),
        hasSailingTelemetryReport: o.bool("hasSailingTelemetryReport"))
}

func evidenceFrom(_ o: OrgJsonObject) throws -> EvidenceEntry {
    let effect = BlockBootstrapResult(metric: .hrvMs, pointEstimate: 1.0, ciLower95: 0.5, ciUpper95: 1.5, baselineMeanResidual: 0.0,
                                      activeMeanResidual: 1.0, baselineCount: try o.int("baselineCount"),
                                      activeCount: try o.int("activeCount"), blockLengthDays: 3, bootstrapIterations: 2000,
                                      practicalThreshold: 1.0)
    let id = try o.str("evidenceId")
    return EvidenceEntry(evidenceId: id, trialId: "T-\(id)", hypothesisId: "H-\(id)", compound: "Compound \(id)", doseMg: 100.0,
                         primaryMetric: .hrvMs, expectedDirection: .increase, verdict: try o.e("verdict"), effect: effect,
                         adherencePct: try o.dbl("adherencePct"), confounderOverlapPct: try o.dbl("confounderOverlapPct"),
                         observedConfounders: [], washoutCleanDays: 3, auditedAtEpochSec: 1_780_000_000, rationale: "synthetic")
}

func dayFrom(_ o: OrgJsonObject) throws -> ArchiveDayRecord {
    try ArchiveDayRecord(
        civilDateIso: o.str("civilDateIso"), wristValid: o.bool("wristValid"), chargePct: o.optDbl("chargePct"),
        hrvRmssdMs: o.optDbl("hrvRmssdMs"), sleepMinutes: o.optDbl("sleepMinutes"), editedSleep: o.bool("editedSleep"),
        sleepHrCoverage: o.optDbl("sleepHrCoverage"), dayStrain: o.dbl("dayStrain"), restModeHonored: o.bool("restModeHonored"),
        bedtimeCaffeineMg: o.dbl("bedtimeCaffeineMg"), hasConfirmedPkDose: o.bool("hasConfirmedPkDose"),
        awake01to05Excursion: o.bool("awake01to05Excursion"), activeTrialPhase: o.optE("activeTrialPhase"),
        auditedEvidenceEntries: o.arr("evidence").map { try evidenceFrom(try $0.object()) }, sailingLoadScore: o.dbl("sailingLoadScore"),
        workouts: o.arr("workouts").map { try workoutFrom(try $0.object()) })
}

func ledgerFrom(_ o: OrgJsonObject) throws -> UnlockLedgerEvaluation {
    var first: [TwinPropId: String] = [:]
    for (prop, date) in try o.v("firstUnlocked").pairs() { first[try en(prop)] = try date.string() }
    let c = try o.arr("counts").map { try $0.int() }
    return UnlockLedgerEvaluation(
        daysScanned: try o.int("daysScanned"), wornDaysCount: try o.int("wornDaysCount"), lifetimeXp: try o.long("lifetimeXp"),
        level: try o.int("level"), unlockedGearMask: try o.long("unlockedGearMask"), firstUnlockedDateByProp: first,
        verifiedSailingDays: c[0], verifiedRunningDays: c[1], verifiedCyclingDays: c[2], verifiedTriathlonDays: c[3],
        verifiedStrengthDays: c[4], honoredRestDays: c[5], verifiedSleepNights: c[6], confirmedPkDays: c[7],
        popperNullVerdictCount: c[8], confirmedTrialCount: c[9])
}

func pondStateFrom(_ a: [OrgJson]) throws -> PondWorldState {
    var s = PondWorldState()
    s.tick = try a[0].int()
    s.gooseX = try a[1].floatBits()
    s.gooseY = try a[2].floatBits()
    s.targetX = try a[3].floatBits()
    s.targetY = try a[4].floatBits()
    s.facingDir = try a[5].int()
    s.mode = try en(a[6])
    s.modeTicksRemaining = try a[7].int()
    s.activeLoop = try en(a[8])
    s.isSwimming = try a[9].bool()
    s.nearLandmark = try optEn(a[10])
    s.tapRippleX = try a[11].optionalFloatBits()
    s.tapRippleY = try a[12].optionalFloatBits()
    s.tapRippleTicksLeft = try a[13].int()
    s.dinghyX = try a[14].floatBits()
    s.dinghyY = try a[15].floatBits()
    s.dinghyDir = try a[16].int()
    s.cameoSpecies = try en(a[17])
    s.cameoX = try a[18].floatBits()
    s.cameoY = try a[19].floatBits()
    s.cameoFacingDir = try a[20].int()
    s.cameoFieldNote = try a[21].optionalString()
    s.hasCompanionFrog = try a[22].bool()
    s.companionFrogX = try a[23].floatBits()
    s.companionFrogY = try a[24].floatBits()
    return s
}

/// Discrete fields exact, `Float`s within 1 ULP. Returns the differing field names.
func pondStateDiff(_ a: PondWorldState, _ e: PondWorldState) -> [String] {
    var d: [String] = []
    func f(_ n: String, _ x: Float?, _ y: Float?) { if !floatClose(x, y) { d.append("\(n) \(x as Any) vs \(y as Any)") } }
    func x<T: Equatable>(_ n: String, _ p: T, _ q: T) { if p != q { d.append("\(n) \(p) vs \(q)") } }
    x("tick", a.tick, e.tick)
    f("gooseX", a.gooseX, e.gooseX)
    f("gooseY", a.gooseY, e.gooseY)
    f("targetX", a.targetX, e.targetX)
    f("targetY", a.targetY, e.targetY)
    x("facingDir", a.facingDir, e.facingDir)
    x("mode", a.mode, e.mode)
    x("modeTicksRemaining", a.modeTicksRemaining, e.modeTicksRemaining)
    x("activeLoop", a.activeLoop, e.activeLoop)
    x("isSwimming", a.isSwimming, e.isSwimming)
    x("nearLandmark", a.nearLandmark, e.nearLandmark)
    f("tapRippleX", a.tapRippleX, e.tapRippleX)
    f("tapRippleY", a.tapRippleY, e.tapRippleY)
    x("tapRippleTicksLeft", a.tapRippleTicksLeft, e.tapRippleTicksLeft)
    f("dinghyX", a.dinghyX, e.dinghyX)
    f("dinghyY", a.dinghyY, e.dinghyY)
    x("dinghyDir", a.dinghyDir, e.dinghyDir)
    x("cameoSpecies", a.cameoSpecies, e.cameoSpecies)
    f("cameoX", a.cameoX, e.cameoX)
    f("cameoY", a.cameoY, e.cameoY)
    x("cameoFacingDir", a.cameoFacingDir, e.cameoFacingDir)
    x("cameoFieldNote", a.cameoFieldNote, e.cameoFieldNote)
    x("hasCompanionFrog", a.hasCompanionFrog, e.hasCompanionFrog)
    f("companionFrogX", a.companionFrogX, e.companionFrogX)
    f("companionFrogY", a.companionFrogY, e.companionFrogY)
    return d
}

func focusName(_ f: PondInspectorFocus) -> String {
    switch f {
    case .goose: "GOOSE"
    case .cameo: "CAMEO"
    case .landmark(let id): "LANDMARK:\(id.rawValue)"
    }
}
