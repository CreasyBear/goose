import Foundation

// `twin/GoosePondWorldEngine.kt`: the `192x120` Pocket Pond topography, the read-time 6-landmark projector, the `O(1)`
// SplitMix64 nocturnal cameo and the 5 Hz wander/swim/steer FSM. World maths stays in Kotlin's `Float` (R6 §1.6 H6), the
// rolls in `SplitMix64` (H2). Kotlin iterates the landmark map in insertion order; this port iterates
// `PondLandmarkId.allCases`, which is the order `projectLandmarks` builds, so the two agree for every projected map.

public enum GoosePondWorldEngine {
    public static let pondWidth: Float = 192
    public static let pondHeight: Float = 120
    public static let worldTickPeriodMs: Int64 = 200

    // Today's 96x96 porthole maps 1:1 to (48..144, 12..108)
    public static let keyholeLeft: Float = 48
    public static let keyholeTop: Float = 12
    public static let keyholeSize: Float = 96
    public static let keyholeGooseFootX: Float = 96
    public static let keyholeGooseFootY: Float = 77

    public static let shoreTopY: Float = 36
    public static let coveCenterX: Float = 96
    public static let coveCenterY: Float = 69
    private static let coveRx: Float = 53
    private static let coveRy: Float = 24.5
    private static let spitRx: Float = 7.5
    private static let spitRy: Float = 3.8

    public static let swimDepthThreshold: Float = 0.08
    public static let deepCoveDepthThreshold: Float = 0.22
    public static let charFullSrcRows = 40
    public static let charSwimSrcRows = 33

    public static let gooseTapHitRadius: Float = 13
    public static let landmarkTapHitRadius: Float = 14
    public static let cameoTapHitRadius: Float = 12
    public static let sprintDistanceThreshold: Float = 56
    public static let tapRippleTicks = 6
    public static let honkBurstTicks = 6

    private static let walkSpeedPx: Float = 2.1
    private static let sprintSpeedPx: Float = 3.4
    private static let swimSpeedPx: Float = 1.65
    private static let dinghySpeedPx: Float = 1.15
    private static let swanSpeedPx: Float = 0.55

    private static let allLilypads: [PondFloraPoint] = [
        PondFloraPoint(x: 64, y: 62, hasBloom: true), PondFloraPoint(x: 121, y: 58, hasBloom: true),
        PondFloraPoint(x: 76, y: 81), PondFloraPoint(x: 86, y: 53), PondFloraPoint(x: 130, y: 75, hasBloom: true),
        PondFloraPoint(x: 60, y: 74),
    ]

    private static let allReeds: [PondFloraPoint] = [
        PondFloraPoint(x: 52, y: 55), PondFloraPoint(x: 136, y: 56), PondFloraPoint(x: 67, y: 87), PondFloraPoint(x: 56, y: 58),
        PondFloraPoint(x: 139, y: 60), PondFloraPoint(x: 124, y: 86),
    ]

    private static let shorePatrolWaypoints: [(Float, Float)] = [(96, 77), (70, 43), (122, 43), (46, 76), (146, 75), (82, 95), (114, 94)]
    private static let coveSwimWaypoints: [(Float, Float)] = [(80, 63), (112, 64), (96, 62), (84, 71), (110, 71)]

    static func portholeToPondX(_ portholeX: Float) -> Float { keyholeLeft + portholeX }
    static func portholeToPondY(_ portholeY: Float) -> Float { keyholeTop + portholeY }
    static func pondToPortholeX(_ pondX: Float) -> Float { pondX - keyholeLeft }
    static func pondToPortholeY(_ pondY: Float) -> Float { pondY - keyholeTop }

    private static func sanitizeZoom(_ t: Float) -> Float { t.isFinite ? t.coerceIn(0, 1) : 1 }

    /// Camera source rect from `(48, 12, 96, 96)` at `t = 0` to `(0, 0, 192, 120)` at `t = 1`.
    static func viewportSrcX(_ zoomOutProgress: Float) -> Float { keyholeLeft * (1 - sanitizeZoom(zoomOutProgress)) }
    static func viewportSrcY(_ zoomOutProgress: Float) -> Float { keyholeTop * (1 - sanitizeZoom(zoomOutProgress)) }
    static func viewportSrcWidth(_ zoomOutProgress: Float) -> Float {
        keyholeSize + (pondWidth - keyholeSize) * sanitizeZoom(zoomOutProgress)
    }
    static func viewportSrcHeight(_ zoomOutProgress: Float) -> Float {
        keyholeSize + (pondHeight - keyholeSize) * sanitizeZoom(zoomOutProgress)
    }

    /// Signed depth: `> 0.08` is swimmable cove water; `<= 0.08` is shore or the keyhole islet at `(96, 77)`.
    public static func pondSignedDepth(_ x: Float, _ y: Float) -> Float {
        if !x.isFinite || !y.isFinite || y < shoreTopY { return -1 }
        let dx = (x - coveCenterX) / coveRx
        let dy = (y - coveCenterY) / coveRy
        let theta = kotlinAtan2(dy, dx)
        let wave = 0.08 * kotlinSin(2 * theta + 0.5) + 0.05 * kotlinCos(3 * theta - 0.4)
        let basin = 1 - (kotlinHypot(dx, dy) + wave)
        let spitR = kotlinHypot((x - keyholeGooseFootX) / spitRx, (y - keyholeGooseFootY) / spitRy)
        let spitDepth = (spitR - 1) * 0.75
        return kotlinMin(basin, spitDepth)
    }

    static func isGooseSwimmingAt(_ x: Float, _ y: Float, sailingPierUnlocked: Bool = false) -> Bool {
        if !x.isFinite || !y.isFinite { return false }
        if sailingPierUnlocked && (103...113).contains(x) && (85...96).contains(y) { return false }
        return pondSignedDepth(x, y) > swimDepthThreshold
    }

    public static func spriteSrcHeight(isSwimming: Bool) -> Int { isSwimming ? charSwimSrcRows : charFullSrcRows }

    static func frameDivisorFor(_ mode: PondBehaviorMode, _ loop: CoreLoopId) -> Int {
        if mode == .honkBurst || loop == .honkJump { return 1 }
        if loop == .z4Z5Sprint { return 1 }
        if mode == .swimCove || loop == .waddle { return 2 }
        return 3
    }

    public static func spriteFrameIndex(_ state: PondWorldState, _ frameCount: Int) -> Int {
        if frameCount <= 1 { return 0 }
        if state.mode == .honkBurst { return (honkBurstTicks &- state.modeTicksRemaining).coerceAtLeast(0) % frameCount }
        return (state.tick / frameDivisorFor(state.mode, state.activeLoop)) % frameCount
    }

    public static func tapRippleFrameIndex(_ ticksLeft: Int) -> Int {
        let elapsed = tapRippleTicks - min(max(ticksLeft, 1), tapRippleTicks)
        return min(max(elapsed / 2, 0), 2)
    }

    public static func isNightBackdrop(_ snap: GooseTwinSignalSnapshot, _ plan: TwinRenderPlan) -> Bool {
        plan.backdrop == .nightCampfireCove || snap.inSleepWindow || snap.localMinuteOfDay >= 19 * 60 || snap.localMinuteOfDay < 5 * 60 + 30
    }

    public static func resolveEcologyTier(_ snap: GooseTwinSignalSnapshot) -> PondEcologyTier {
        let charge = snap.chargePct.flatMap { $0.isFinite ? $0 : nil }
        if snap.restModeActive || (charge.map { $0 < 36.0 } ?? false) { return .rest }
        if snap.recoveryTier == .high || (charge.map { $0 >= SchmittHysteresisResolver.greenChargeEnterPct } ?? false) { return .high }
        return .steady
    }

    public static func activeLilypads(_ ecology: PondEcologyTier) -> [PondFloraPoint] {
        switch ecology {
        case .high: allLilypads
        case .steady: Array(allLilypads[0..<3])
        case .rest: Array(allLilypads[0..<2])
        }
    }

    public static func activeReeds(_ ecology: PondEcologyTier) -> [PondFloraPoint] {
        switch ecology {
        case .high: allReeds
        case .steady: Array(allReeds[0..<4])
        case .rest: Array(allReeds[0..<2])
        }
    }

    private static let defaultVaultSeed = Int64(bitPattern: 0x9E37_79B9_7F4A_7C15)

    /// Kotlin `parseUnsignedLong(clean.take(16), 16)` after trimming and dropping one `0x` then one `0X` prefix.
    public static func parseVaultSeed(_ vaultSeedHex: String) -> Int64 {
        var clean = Substring(vaultSeedHex.kotlinTrim())
        if clean.hasPrefix("0x") { clean = clean.dropFirst(2) }
        if clean.hasPrefix("0X") { clean = clean.dropFirst(2) }
        if clean.isEmpty { return defaultVaultSeed }
        let head = String(decoding: Array(clean.utf16.prefix(16)), as: UTF16.self)
        // shortcut: ASCII hex only; Java `Character.digit` also takes non-ASCII digits. Upgrade if seeds ever carry them.
        guard !head.hasPrefix("-"), head != "+", let v = UInt64(head, radix: 16) else { return defaultVaultSeed }
        return Int64(bitPattern: v)
    }

    private static func parseCivilEpochDay(_ civilDateIso: String) -> Int64 { PkLocalDate(iso: civilDateIso)?.epochDay ?? 0 }

    /// `projectLandmarks` output in `PondLandmarkId` declaration order (Kotlin's build order); never iterate the map (D38 B3).
    package static func landmarksInOrder(_ landmarks: [PondLandmarkId: PondLandmarkStatus]) -> [PondLandmarkStatus] {
        PondLandmarkId.allCases.compactMap { landmarks[$0] }
    }

    /// Read-time projection of the 6 habit landmarks (`Lv.0` survey stake to `Lv.3` monument). Popper null verdicts
    /// count the same as positive ones.
    package static func projectLandmarks(_ inputs: PondLandmarkUnlockInputs, _ snap: GooseTwinSignalSnapshot) -> [PondLandmarkId: PondLandmarkStatus] {
        let ledger = inputs.ledger
        var out: [PondLandmarkId: PondLandmarkStatus] = [:]

        // 1. MOON_SHRINE: sleep nights + audited verdicts
        let verdicts = max(inputs.auditedVerdictCount, ledger.confirmedTrialCount + ledger.popperNullVerdictCount)
        let totalTrials = max(inputs.trialCount, verdicts, snap.activeTrial != nil ? 1 : 0)
        let sleepNights = ledger.verifiedSleepNights
        let moonTier = sleepNights >= 30 || verdicts >= 2 ? 3 : sleepNights >= 14 || verdicts >= 1 ? 2 : sleepNights >= 3 || totalTrials >= 1 ? 1 : 0
        out[.moonShrine] = PondLandmarkStatus(
            id: .moonShrine, tier: moonTier, metricSummary: "\(sleepNights) sleep nights · \(verdicts) audited verdicts",
            plaqueCopy: moonTier > 0
                ? "Lv.\(moonTier) Lunar Basin · \(sleepNights) verified sleep nights and \(verdicts) N-of-1 verdicts (null verdicts honored equally)."
                : "North Ridge survey stake · Earned after 3 verified sleep nights (>= 7h) or 1 N-of-1 protocol.")

        // 2. ESPRESSO_SHACK: confirmed PK days + personal half-life
        let pkDays = ledger.confirmedPkDays
        let espressoTier = pkDays >= 30 || (pkDays >= 1 && inputs.hasCustomCaffeineHalfLife) ? 3 : pkDays >= 10 ? 2 : pkDays >= 1 ? 1 : 0
        let activeMg = (snap.caffeineActiveNowMg.isFinite ? snap.caffeineActiveNowMg : 0.0).coerceAtLeast(0.0).kotlinRoundToInt
        let hlNote = inputs.hasCustomCaffeineHalfLife ? "personal half-life calibrated" : "Bateman kinetics active"
        out[.espressoShack] = PondLandmarkStatus(
            id: .espressoShack, tier: espressoTier, metricSummary: "\(pkDays) PK days · \(activeMg) mg active now",
            plaqueCopy: espressoTier > 0
                ? "Lv.\(espressoTier) Braun Kiosk · \(pkDays) PK days logged (\(hlNote) · \(activeMg) mg circulating)."
                : "Northeast Terrace survey stake · Earned on first logged pharmacokinetic dose curve.")

        // 3. SAILING_PIER: verified sailing days, else telemetry session days
        let sailEffective = max(ledger.verifiedSailingDays.coerceAtLeast(0), inputs.sailingSessionCount.coerceAtLeast(0))
        let sailTier = sailEffective >= 10 ? 3 : sailEffective >= 5 ? 2 : sailEffective >= 1 ? 1 : 0
        out[.sailingPier] = PondLandmarkStatus(
            id: .sailingPier, tier: sailTier, metricSummary: "\(sailEffective) maritime sessions",
            plaqueCopy: sailTier > 0
                ? "Lv.\(sailTier) Fremantle Jetty · \(sailEffective) maritime sessions logged; autonomous cove dinghy deployed."
                : "South Pier survey stake · Earned after 1 verified sailing workout or telemetry session.")

        // 4. COZY_CAMPFIRE: Rest Mode / Charge < 36 % auto-kindles; tiers from honored rest days
        let finiteCharge = snap.chargePct.flatMap { $0.isFinite ? $0 : nil }
        let autoKindled = snap.restModeActive || (finiteCharge.map { $0 < 36.0 } ?? false)
        let restDays = ledger.honoredRestDays
        let fireTier = restDays >= 10 ? 3 : restDays >= 3 ? 2 : restDays >= 1 || autoKindled ? 1 : 0
        let kindledTag = autoKindled ? "Warm ember hearth active for recovery conservation" : "Driftwood hearth banked"
        out[.cozyCampfire] = PondLandmarkStatus(
            id: .cozyCampfire, tier: fireTier, isAutoKindled: autoKindled && restDays == 0,
            metricSummary: autoKindled ? "Rest hearth active · \(restDays) rest days" : "\(restDays) honored rest days",
            plaqueCopy: fireTier > 0
                ? "Lv.\(fireTier) Shore Hearth · \(kindledTag) (\(restDays) honored low-strain rest days)."
                : "West Bank survey stake · Kindles automatically on Charge < 36% or honored Rest Mode days.")

        // 5. CEDAR_TRACK: verified run + bike + tri + strength days
        let workoutDays = ledger.verifiedRunningDays + ledger.verifiedCyclingDays + ledger.verifiedTriathlonDays + ledger.verifiedStrengthDays
        let trackTier = workoutDays >= 15 ? 3 : workoutDays >= 5 ? 2 : workoutDays >= 1 ? 1 : 0
        out[.cedarTrack] = PondLandmarkStatus(
            id: .cedarTrack, tier: trackTier, metricSummary: "\(workoutDays) verified training days",
            plaqueCopy: trackTier > 0
                ? "Lv.\(trackTier) Cedar Sauna & Loop · \(workoutDays) optical/GPS/strength training days verified."
                : "East Clearing survey stake · Earned after 1 provenance-verified run, ride, triathlon, or strength day.")

        // 6. LAB_GREENHOUSE: active stack, biomarker panels, trials and verdicts
        let panels = inputs.biomarkerPanelCount
        let inActivePhase = snap.activeTrial?.isInActiveInterventionPhase == true
        let labTier = panels >= 2 || verdicts >= 2 ? 3
            : inActivePhase || (panels >= 1 && totalTrials >= 1) || verdicts >= 1 ? 2
            : inputs.activeStackCount >= 1 || panels >= 1 || totalTrials >= 1 ? 1 : 0
        out[.labGreenhouse] = PondLandmarkStatus(
            id: .labGreenhouse, tier: labTier,
            metricSummary: "\(inputs.activeStackCount) stack · \(panels) panels · \(totalTrials) trials",
            plaqueCopy: labTier > 0
                ? "Lv.\(labTier) Geodesic Conservatory · \(panels) biomarker panels, \(inputs.activeStackCount) stack items, \(totalTrials) N-of-1 protocols."
                : "Southwest Spit survey stake · Earned via active supplement stack, bloodwork panel, or N-of-1 protocol.")
        return out
    }

    private static func signedDelta(_ d: Int) -> String { d >= 0 ? "+\(d)" : "\(d)" }

    /// `O(1)` deterministic nocturnal visitor (no background timers).
    static func resolveNocturnalCameo(_ snap: GooseTwinSignalSnapshot, _ landmarks: [PondLandmarkId: PondLandmarkStatus],
                                             vaultSeed: Int64) -> PondNocturnalCameo {
        let sleepMin = snap.sleepMinutes.flatMap { $0.isFinite ? $0 : nil } ?? 0.0
        if sleepMin < 360.0 { return PondNocturnalCameo() }

        let epochDay = parseCivilEpochDay(snap.civilDateIso)
        let rhr = snap.restingHrBpm
        let rhrBase = snap.rhrBaseline7dBpm.flatMap { $0.isFinite ? $0 : nil }
        let hrv = snap.hrvRmssdMs.flatMap { $0.isFinite ? $0 : nil }
        let hrvBase = snap.hrvBaseline7dMs.flatMap { $0.isFinite ? $0 : nil } ?? hrv

        let primaryMix = SplitMix64.mix(seed: vaultSeed, index: epochDay ^ Int64(Int32(truncatingIfNeeded: rhr ?? 0)))
        let rollKey = ((hrv ?? 0.0).kotlinRoundToLong << 12) ^ sleepMin.kotlinRoundToLong
        let unitRoll = SplitMix64.unitDouble(seed: primaryMix, index: rollKey)

        let rhrNadirFavorable = rhr.flatMap { r in rhrBase.map { Double(r) <= $0 + 1.0 } } ?? false
        let pierOrShrineBuilt = landmarks[.sailingPier]?.isUnlocked == true || landmarks[.moonShrine]?.isUnlocked == true
        let swanAppears = rhrNadirFavorable || (pierOrShrineBuilt && unitRoll < 0.60)

        let hrvSteady = hrv.flatMap { h in hrvBase.map { h >= $0 * 0.95 } } ?? false
        let highRecovery = (snap.chargePct.flatMap { $0.isFinite ? $0 : nil } ?? 0.0) >= 75.0 || snap.recoveryTier == .high

        if swanAppears {
            var cameo = PondNocturnalCameo()
            cameo.species = .perthBlackSwan
            cameo.x = 70 + Float(SplitMix64.unitDouble(seed: primaryMix, index: 17)) * 10
            cameo.y = 61 + Float(SplitMix64.unitDouble(seed: primaryMix, index: 31)) * 3
            let rhrDetail: String
            if let rhr, let rhrBase {
                rhrDetail = "Last night RHR \(rhr) bpm (\(signedDelta((Double(rhr) - rhrBase).kotlinRoundToInt)) vs 7d)"
            } else if let rhr {
                rhrDetail = "Last night RHR \(rhr) bpm"
            } else {
                let total = sleepMin.kotlinToInt
                let m = total % 60
                rhrDetail = "Overnight sleep \(total / 60)h \(m < 10 ? "0" : "")\(m)m"
            }
            cameo.facingDir = primaryMix & 1 == 0 ? -1 : 1
            cameo.fieldNote = "\(rhrDetail) · Perth Black Swan glided in before dawn."
            cameo.hasCompanionFrog = hrvSteady && highRecovery
            return cameo
        }

        if hrvSteady, let hrv {
            let padChoices = activeLilypads(resolveEcologyTier(snap))
            let shifted = Int32(truncatingIfNeeded: Int64(bitPattern: UInt64(bitPattern: primaryMix) >> 8))
            let padIdx = Int(shifted & 0x7FFF_FFFF) % padChoices.count
            let pad = padChoices[padIdx]
            let hrvDetail: String
            if let base = snap.hrvBaseline7dMs, base.isFinite {
                hrvDetail = "Last night HRV \(hrv.kotlinRoundToInt) ms (\(signedDelta((hrv - base).kotlinRoundToInt)) vs 7d)"
            } else {
                hrvDetail = "Last night HRV \(hrv.kotlinRoundToInt) ms"
            }
            var cameo = PondNocturnalCameo()
            cameo.species = .lilypadFrog
            cameo.x = Float(pad.x)
            cameo.y = Float(pad.y - 1)
            cameo.facingDir = 1
            cameo.fieldNote = "\(hrvDetail) · Dr. Rana perched on lotus pad #\(padIdx + 1)."
            return cameo
        }
        return PondNocturnalCameo()
    }

    /// Initial state aligned with Today's porthole keyhole `(96, 77)`.
    public static func initialState(_ snap: GooseTwinSignalSnapshot, _ plan: TwinRenderPlan,
                                    _ landmarks: [PondLandmarkId: PondLandmarkStatus], vaultSeed: Int64) -> PondWorldState {
        let cameo = resolveNocturnalCameo(snap, landmarks, vaultSeed: vaultSeed)
        let offWrist = plan.state == .offWrist
        var s = PondWorldState()
        s.gooseX = keyholeGooseFootX
        s.gooseY = keyholeGooseFootY
        s.targetX = keyholeGooseFootX
        s.targetY = keyholeGooseFootY
        s.modeTicksRemaining = offWrist ? 60 : 4
        s.activeLoop = offWrist ? .offWristSignpost : (plan.loop == .honkJump ? .idlePerch : plan.loop)
        s.cameoSpecies = cameo.species
        s.cameoX = cameo.x
        s.cameoY = cameo.y
        s.cameoFacingDir = cameo.facingDir
        s.cameoFieldNote = cameo.fieldNote
        s.hasCompanionFrog = cameo.hasCompanionFrog
        s.companionFrogX = cameo.companionFrogX
        s.companionFrogY = cameo.companionFrogY
        return s
    }

    private static func safeX(_ x: Float) -> Float { x.isFinite ? x.coerceIn(12, 180) : keyholeGooseFootX }
    private static func safeY(_ y: Float) -> Float { y.isFinite ? y.coerceIn(shoreTopY, 112) : keyholeGooseFootY }
    private static func facing(_ dx: Float, _ current: Int) -> Int { Swift.abs(dx) > 0.25 ? (dx >= 0 ? 1 : -1) : current }

    /// Advances the pond by one 200 ms tick; deterministic for identical `(state, snap, vaultSeed)`.
    public static func step(_ rawState: PondWorldState, _ snap: GooseTwinSignalSnapshot, _ plan: TwinRenderPlan,
                            _ landmarks: [PondLandmarkId: PondLandmarkStatus], vaultSeed: Int64) -> PondWorldState {
        var state = rawState
        if !(rawState.gooseX.isFinite && rawState.gooseY.isFinite && rawState.targetX.isFinite && rawState.targetY.isFinite
             && rawState.dinghyX.isFinite && rawState.dinghyY.isFinite && rawState.cameoX.isFinite && rawState.cameoY.isFinite) {
            let gx = safeX(rawState.gooseX), gy = safeY(rawState.gooseY)
            state.gooseX = gx
            state.gooseY = gy
            state.targetX = rawState.targetX.isFinite ? rawState.targetX.coerceIn(12, 180) : gx
            state.targetY = rawState.targetY.isFinite ? rawState.targetY.coerceIn(shoreTopY, 112) : gy
            state.dinghyX = rawState.dinghyX.isFinite ? rawState.dinghyX.coerceIn(62, 130) : 88
            state.dinghyY = rawState.dinghyY.isFinite ? rawState.dinghyY.coerceIn(61, 69) : 65
            state.cameoX = rawState.cameoX.isFinite ? rawState.cameoX.coerceIn(66, 118) : 76
            state.cameoY = rawState.cameoY.isFinite ? rawState.cameoY.coerceIn(shoreTopY, 112) : 63
            state.tapRippleX = rawState.tapRippleX.flatMap { $0.isFinite ? $0 : nil }
            state.tapRippleY = rawState.tapRippleY.flatMap { $0.isFinite ? $0 : nil }
        }
        let nextTick = (state.tick &+ 1) & 0x3FFF_FFFF
        let nextRippleLeft = (state.tapRippleTicksLeft &- 1).coerceAtLeast(0)
        let nextRippleX = nextRippleLeft > 0 ? state.tapRippleX.flatMap { $0.isFinite ? $0 : nil } : nil
        let nextRippleY = nextRippleLeft > 0 ? state.tapRippleY.flatMap { $0.isFinite ? $0 : nil } : nil

        let pierUnlocked = landmarks[.sailingPier]?.isUnlocked == true
        var dX = state.dinghyX, dY = state.dinghyY, dDir = state.dinghyDir
        if pierUnlocked {
            let candX = dX + Float(dDir) * dinghySpeedPx
            if pondSignedDepth(candX, dY) < 0.24 || !(62...130).contains(candX) {
                dDir = -dDir
                let laneShift = Int((UInt64(bitPattern: SplitMix64.mix(seed: vaultSeed, index: Int64(nextTick))) >> 16) & 0x7) - 3
                dY = (65 + Float(laneShift)).coerceIn(61, 69)
            } else {
                dX = candX
            }
        }

        var cX = state.cameoX, cDir = state.cameoFacingDir
        if state.cameoSpecies == .perthBlackSwan {
            let candSwanX = cX + Float(cDir) * swanSpeedPx
            if pondSignedDepth(candSwanX, state.cameoY) < deepCoveDepthThreshold || !(66...118).contains(candSwanX) {
                cDir = -cDir
            } else {
                cX = candSwanX
            }
        }

        // Shared tail of every branch: tick, ripple, dinghy and swan advance.
        func advanced(_ s: PondWorldState) -> PondWorldState {
            var s = s
            s.tick = nextTick
            s.tapRippleX = nextRippleX
            s.tapRippleY = nextRippleY
            s.tapRippleTicksLeft = nextRippleLeft
            s.dinghyX = dX
            s.dinghyY = dY
            s.dinghyDir = dDir
            s.cameoX = cX
            s.cameoFacingDir = cDir
            return s
        }

        // Epistemic refusal: OFF_WRIST leaves the [GONE HONKIN'] signpost at (96, 77)
        if plan.state == .offWrist {
            var s = advanced(state)
            s.gooseX = keyholeGooseFootX
            s.gooseY = keyholeGooseFootY
            s.targetX = keyholeGooseFootX
            s.targetY = keyholeGooseFootY
            s.mode = .perchIdle
            s.modeTicksRemaining = 30
            s.activeLoop = .offWristSignpost
            s.isSwimming = false
            s.nearLandmark = nil
            return s
        }

        // Moving modes
        if state.mode == .steerToTap || state.mode == .walkToLandmark || state.mode == .swimCove {
            let dx = state.targetX - state.gooseX
            let dy = state.targetY - state.gooseY
            let dist = kotlinHypot(dx, dy)
            let currentlySwimming = isGooseSwimmingAt(state.gooseX, state.gooseY, sailingPierUnlocked: pierUnlocked)
            let speed = currentlySwimming ? swimSpeedPx : (state.activeLoop == .z4Z5Sprint ? sprintSpeedPx : walkSpeedPx)

            if dist <= speed {
                let arrivedX = state.targetX.coerceIn(12, 180)
                let arrivedY = state.targetY.coerceIn(shoreTopY, 112)
                let arrivedSwim = isGooseSwimmingAt(arrivedX, arrivedY, sailingPierUnlocked: pierUnlocked)
                let nearLm = nearestUnlockedLandmark(arrivedX, arrivedY, landmarks)
                let nextMode: PondBehaviorMode = nearLm == .cozyCampfire ? .napByCampfire : (nearLm != nil ? .dwellAtLandmark : .perchIdle)
                var s = advanced(state)
                s.gooseX = arrivedX
                s.gooseY = arrivedY
                s.mode = nextMode
                s.modeTicksRemaining = arrivedSwim ? 8 : 14
                s.activeLoop = resolveDwellLoop(nextMode, nearLm, arrivedSwim, plan)
                s.isSwimming = arrivedSwim
                s.nearLandmark = nearLm
                return s
            }

            let stepRatio = speed / dist
            let nextX = (state.gooseX + dx * stepRatio).coerceIn(12, 180)
            let nextY = (state.gooseY + dy * stepRatio).coerceIn(shoreTopY, 112)
            let nextSwim = isGooseSwimmingAt(nextX, nextY, sailingPierUnlocked: pierUnlocked)
            let moveLoop: CoreLoopId =
                nextSwim ? .waddle
                : state.mode == .steerToTap && state.activeLoop == .z4Z5Sprint && dist > 18 ? .z4Z5Sprint
                : plan.state == .z4Z5Sprint ? .z4Z5Sprint
                : .waddle
            var s = advanced(state)
            s.gooseX = nextX
            s.gooseY = nextY
            s.facingDir = facing(dx, state.facingDir)
            s.mode = state.mode == .steerToTap ? .steerToTap : (nextSwim ? .swimCove : .walkToLandmark)
            s.activeLoop = moveLoop
            s.isSwimming = nextSwim
            s.nearLandmark = nearestUnlockedLandmark(nextX, nextY, landmarks)
            return s
        }

        // Stationary and burst modes with bounded hold budgets
        let remaining = state.modeTicksRemaining &- 1
        if remaining > 0 {
            var s = advanced(state)
            s.modeTicksRemaining = remaining
            s.isSwimming = isGooseSwimmingAt(state.gooseX, state.gooseY, sailingPierUnlocked: pierUnlocked)
            return s
        }
        return chooseNextAutonomousTarget(advanced(state), snap, plan, landmarks, vaultSeed: vaultSeed, pierUnlocked: pierUnlocked)
    }

    /// Selects `landmarkId` directly (quick-strip chip or a landmark tap), bypassing goose and cameo hit-testing.
    static func selectLandmark(_ state: PondWorldState, _ landmarkId: PondLandmarkId, _ snap: GooseTwinSignalSnapshot,
                                      _ plan: TwinRenderPlan, _ landmarks: [PondLandmarkId: PondLandmarkStatus]) -> PondTapOutcome {
        let offWrist = plan.state == .offWrist
        let status = landmarks[landmarkId]
        let slot = status?.slot ?? landmarkId.defaultSlot
        let safeGooseX = safeX(state.gooseX), safeGooseY = safeY(state.gooseY)
        let pierUnlocked = landmarks[.sailingPier]?.isUnlocked == true

        var next = state
        if !offWrist && status?.isUnlocked == true {
            let dx = slot.standX - safeGooseX
            let dist = kotlinHypot(dx, slot.standY - safeGooseY)
            if dist <= 1.5 {
                let arrivedSwim = isGooseSwimmingAt(slot.standX, slot.standY, sailingPierUnlocked: pierUnlocked)
                let dwellMode: PondBehaviorMode = landmarkId == .cozyCampfire ? .napByCampfire : .dwellAtLandmark
                next.gooseX = slot.standX
                next.gooseY = slot.standY
                next.targetX = slot.standX
                next.targetY = slot.standY
                next.mode = dwellMode
                next.modeTicksRemaining = max(state.modeTicksRemaining, 14)
                next.activeLoop = resolveDwellLoop(dwellMode, landmarkId, arrivedSwim, plan)
                next.isSwimming = arrivedSwim
                next.nearLandmark = landmarkId
            } else {
                let currentlySwim = isGooseSwimmingAt(safeGooseX, safeGooseY, sailingPierUnlocked: pierUnlocked)
                let sprint = !currentlySwim && dist > sprintDistanceThreshold && (snap.chargePct ?? 0.0) >= 50.0
                next.gooseX = safeGooseX
                next.gooseY = safeGooseY
                next.targetX = slot.standX
                next.targetY = slot.standY
                next.facingDir = facing(dx, state.facingDir)
                next.mode = .steerToTap
                next.activeLoop = sprint ? .z4Z5Sprint : .waddle
            }
        } else {
            next.gooseX = safeGooseX
            next.gooseY = safeGooseY
        }
        return PondTapOutcome(state: next, targetKind: .landmarkSelect, focus: .landmark(landmarkId), piezoCue: .gachaponCrankClick)
    }

    /// Taps in world coordinates: goose (`<= 13`) honks, cameo (`<= 12`) inspects, landmark (`<= 14`) steers there,
    /// anything else ripples the water and steers to the tap.
    public static func onTap(_ state: PondWorldState, tapWorldX: Float, tapWorldY: Float, _ snap: GooseTwinSignalSnapshot,
                             _ plan: TwinRenderPlan, _ landmarks: [PondLandmarkId: PondLandmarkStatus]) -> PondTapOutcome {
        if !tapWorldX.isFinite || !tapWorldY.isFinite {
            return PondTapOutcome(state: state, targetKind: .openWaterOrShore, focus: .goose, piezoCue: .gachaponCrankClick)
        }
        let x = tapWorldX.coerceIn(0, pondWidth)
        let y = tapWorldY.coerceIn(0, pondHeight)
        let safeGooseX = safeX(state.gooseX), safeGooseY = safeY(state.gooseY)

        // 1. Goose (or the OFF_WRIST signpost)
        let gooseDist = kotlinHypot(x - safeGooseX, y - (safeGooseY - 8))
        let footDist = kotlinHypot(x - safeGooseX, y - safeGooseY)
        if kotlinMin(gooseDist, footDist) <= gooseTapHitRadius { return tapGoose(state, plan) }

        // 2. Nocturnal cameo
        if state.cameoSpecies != .none {
            let cameoDist = state.cameoX.isFinite && state.cameoY.isFinite
                ? kotlinHypot(x - state.cameoX, y - state.cameoY) : Float.greatestFiniteMagnitude
            let frogDist = state.hasCompanionFrog && state.companionFrogX.isFinite && state.companionFrogY.isFinite
                ? kotlinHypot(x - state.companionFrogX, y - state.companionFrogY) : Float.greatestFiniteMagnitude
            if kotlinMin(cameoDist, frogDist) <= cameoTapHitRadius { return tapCameo(state) }
        }

        // 3. Landmark or survey stake
        var best: PondLandmarkId?
        var bestDist = Float.greatestFiniteMagnitude
        for lm in PondLandmarkId.allCases {
            let slot = landmarks[lm]?.slot ?? lm.defaultSlot
            let d = kotlinHypot(x - Float(slot.anchorX), y - Float(slot.anchorY))
            if d <= landmarkTapHitRadius && d < bestDist {
                bestDist = d
                best = lm
            }
        }
        if let best { return tapLandmark(state, best, snap, plan, landmarks) }
        return tapOpenGround(state, x, y, snap, plan, landmarks)
    }

    public static func tapGoose(_ state: PondWorldState, _ plan: TwinRenderPlan) -> PondTapOutcome {
        if plan.state == .offWrist {
            return PondTapOutcome(state: state, targetKind: .gooseHonk, focus: .goose, piezoCue: .offWristSadHonk)
        }
        var s = state
        s.gooseX = safeX(state.gooseX)
        s.gooseY = safeY(state.gooseY)
        s.mode = .honkBurst
        s.modeTicksRemaining = honkBurstTicks
        s.activeLoop = .honkJump
        return PondTapOutcome(state: s, targetKind: .gooseHonk, focus: .goose, piezoCue: resolveTapHonkCue(plan))
    }

    public static func tapCameo(_ state: PondWorldState) -> PondTapOutcome {
        PondTapOutcome(state: state, targetKind: .cameoSelect, focus: .cameo, piezoCue: .gachaponCrankClick)
    }

    public static func tapLandmark(_ state: PondWorldState, _ id: PondLandmarkId, _ snap: GooseTwinSignalSnapshot, _ plan: TwinRenderPlan,
                                   _ landmarks: [PondLandmarkId: PondLandmarkStatus]) -> PondTapOutcome {
        selectLandmark(state, id, snap, plan, landmarks)
    }

    static func tapOpenGround(_ state: PondWorldState, _ x: Float, _ y: Float, _ snap: GooseTwinSignalSnapshot,
                                     _ plan: TwinRenderPlan, _ landmarks: [PondLandmarkId: PondLandmarkStatus]) -> PondTapOutcome {
        let safeGooseX = safeX(state.gooseX), safeGooseY = safeY(state.gooseY)
        let clampedX = x.coerceIn(12, 180)
        let clampedY = y.coerceIn(shoreTopY, 112)
        var s = state
        s.tapRippleX = clampedX
        s.tapRippleY = clampedY
        s.tapRippleTicksLeft = tapRippleTicks
        if plan.state == .offWrist {
            return PondTapOutcome(state: s, targetKind: .openWaterOrShore, focus: .goose, piezoCue: .gachaponCrankClick)
        }
        let dx = clampedX - safeGooseX
        let dist = kotlinHypot(dx, clampedY - safeGooseY)
        let pierUnlocked = landmarks[.sailingPier]?.isUnlocked == true
        let currentlySwim = isGooseSwimmingAt(safeGooseX, safeGooseY, sailingPierUnlocked: pierUnlocked)
        let sprint = !currentlySwim && dist > sprintDistanceThreshold && (snap.chargePct ?? 0.0) >= 50.0
        s.gooseX = safeGooseX
        s.gooseY = safeGooseY
        s.targetX = clampedX
        s.targetY = clampedY
        s.facingDir = facing(dx, state.facingDir)
        s.mode = .steerToTap
        s.activeLoop = sprint ? .z4Z5Sprint : .waddle
        return PondTapOutcome(state: s, targetKind: .openWaterOrShore, focus: .goose, piezoCue: .gachaponCrankClick)
    }

    /// Overlays landmark dwell props onto `basePlan` without overwriting confounder sockets or `OFF_WRIST` refusal.
    public static func effectivePondRenderPlan(_ basePlan: TwinRenderPlan, _ state: PondWorldState,
                                               _ landmarks: [PondLandmarkId: PondLandmarkStatus]) -> TwinRenderPlan {
        if basePlan.state == .offWrist { return basePlan }
        let near = state.nearLandmark.flatMap { landmarks[$0]?.isUnlocked == true ? $0 : nil }
        var sockets = basePlan.sockets
        var eyeOverlay = basePlan.eyeOverlay
        func putIfAbsent(_ slot: SocketSlot, _ prop: TwinPropId) { if sockets[slot] == nil { sockets[slot] = prop } }

        if state.isSwimming {
            // Swimming sheds land mounts and footwear
            sockets[.mount] = nil
            sockets[.feet] = nil
        } else if let near, state.mode == .dwellAtLandmark || state.mode == .napByCampfire {
            switch near {
            case .espressoShack: putIfAbsent(.beak, .mokaEspressoPot)
            case .sailingPier: putIfAbsent(.head, .captainsHat)
            case .cozyCampfire: putIfAbsent(.back, .knittedBayerBlanket)
            case .cedarTrack:
                putIfAbsent(.head, .terrySweatband)
                putIfAbsent(.feet, .carbonRunningShoes)
            case .labGreenhouse: if eyeOverlay == nil { eyeOverlay = .labGoggles }
            case .moonShrine: putIfAbsent(.head, .sleepCap)
            }
        }

        var plan = basePlan
        plan.loop = state.activeLoop
        plan.sockets = sockets
        plan.eyeOverlay = eyeOverlay
        plan.honkBurstActive = state.mode == .honkBurst
        return plan
    }

    /// The bottom plaque / quip card for the focused inspector target.
    static func compileInspectorCard(_ focus: PondInspectorFocus, _ state: PondWorldState, _ snap: GooseTwinSignalSnapshot,
                                            _ plan: TwinRenderPlan, _ landmarks: [PondLandmarkId: PondLandmarkStatus]) -> PondInspectorCard {
        switch focus {
        case .goose:
            let quip = GooseQuipCompiler.compile(snap, effectivePondRenderPlan(plan, state, landmarks))
            let gx = state.gooseX.isFinite ? state.gooseX.kotlinRoundToInt : keyholeGooseFootX.kotlinToInt
            let gy = state.gooseY.isFinite ? state.gooseY.kotlinRoundToInt : keyholeGooseFootY.kotlinToInt
            let activityLabel: String
            if plan.state == .offWrist {
                activityLabel = "OFF-WRIST SIGNPOST · (96, 77)"
            } else if state.mode == .honkBurst {
                activityLabel = "HONK BURST!"
            } else if state.isSwimming {
                activityLabel = "SWIMMING COVE · (\(gx), \(gy))"
            } else if let near = state.nearLandmark {
                activityLabel = "AT \(near.shortLabel.uppercasedUS)"
            } else {
                activityLabel = "\(state.mode.rawValue.replacingOccurrences(of: "_", with: " ")) · (\(gx), \(gy))"
            }
            return PondInspectorCard(
                kicker: "POCKET POND · \(activityLabel)",
                title: plan.state == .offWrist ? TwinRenderPlan.offWristSignpostLabel : "Silly Goose",
                subtitle: "State \(plan.state.rawValue.replacingOccurrences(of: "_", with: " "))",
                body: quip.text, portal: quip.portal, portalBadgeLabel: quip.portalBadgeLabel)

        case .landmark(let lm):
            let status = landmarks[lm] ?? PondLandmarkStatus(id: lm, tier: 0, metricSummary: "Unbuilt slot",
                                                             plaqueCopy: "Unbuilt shoreline survey stake.")
            let tierTag = status.tier > 0 ? "LV.\(status.tier) LANDMARK" : "UNBUILT SURVEY STAKE"
            return PondInspectorCard(kicker: "\(status.slot.compassLabel.uppercasedUS) · \(tierTag)", title: lm.displayName,
                                     subtitle: status.metricSummary, body: status.plaqueCopy, portal: lm.portal,
                                     portalBadgeLabel: lm.portalBadgeLabel)

        case .cameo:
            let (title, portal, badge): (String, QuipPortal, String?) = switch state.cameoSpecies {
            case .perthBlackSwan: ("Perth Black Swan", .sleepDetail, "SLEEP ›")
            case .lilypadFrog: ("Dr. Rana · Lilypad Frog", .recoveryDetail, "RECOVERY ›")
            case .none: ("Quiet Cove Water", .none, nil)
            }
            return PondInspectorCard(
                kicker: "NOCTURNAL VISITOR · RHR-NADIR CAMEO", title: title,
                subtitle: state.hasCompanionFrog ? "Accompanied by Dr. Rana on lotus pad" : "Overnight biometric visitor",
                body: state.cameoFieldNote ?? "Cove calm overnight.", portal: portal, portalBadgeLabel: badge)
        }
    }

    private static func resolveTapHonkCue(_ plan: TwinRenderPlan) -> PiezoCueId {
        if let cue = plan.piezoCueOnTransition { return cue }
        switch plan.state {
        case .offWrist: return .offWristSadHonk
        case .caffeinePeak, .batemanWiredEye: return .espressoDoubleHonk
        case .sleepLoaf: return .sleepyLoafMurmur
        default: return .classicHonk
        }
    }

    private static func nearestUnlockedLandmark(_ x: Float, _ y: Float, _ landmarks: [PondLandmarkId: PondLandmarkStatus]) -> PondLandmarkId? {
        var best: PondLandmarkId?
        var bestDist: Float = 18
        for id in PondLandmarkId.allCases {
            guard let status = landmarks[id], status.isUnlocked else { continue }
            let dStand = kotlinHypot(x - status.slot.standX, y - status.slot.standY)
            let dAnchor = kotlinHypot(x - Float(status.slot.anchorX), y - Float(status.slot.anchorY))
            let d = kotlinMin(dStand, dAnchor)
            if d <= bestDist {
                bestDist = d
                best = id
            }
        }
        return best
    }

    private static func resolveDwellLoop(_ mode: PondBehaviorMode, _ nearLandmark: PondLandmarkId?, _ isSwimming: Bool,
                                         _ plan: TwinRenderPlan) -> CoreLoopId {
        if isSwimming { return .waddle }
        if mode == .napByCampfire || plan.state == .sleepLoaf { return .sleepLoaf }
        if plan.state == .batemanWiredEye { return .batemanWiredEye }
        if nearLandmark == .moonShrine || plan.state == .breathworkFloat { return .breathworkFloat }
        if plan.state == .postMealPeckGulp { return .postMealPeckGulp }
        return .idlePerch
    }

    private static func chooseNextAutonomousTarget(_ state: PondWorldState, _ snap: GooseTwinSignalSnapshot, _ plan: TwinRenderPlan,
                                                   _ landmarks: [PondLandmarkId: PondLandmarkStatus], vaultSeed: Int64,
                                                   pierUnlocked: Bool) -> PondWorldState {
        let epochDay = parseCivilEpochDay(snap.civilDateIso)
        let mix = SplitMix64.mix(seed: vaultSeed, index: (epochDay << 20) ^ Int64(state.tick))
        let uChoice = SplitMix64.unitDouble(seed: mix, index: 1)
        let uSub = SplitMix64.unitDouble(seed: mix, index: 2)

        let isAm = (330...690).contains(snap.localMinuteOfDay)
        let isNight = isNightBackdrop(snap, plan)
        let lowChargeOrRest = snap.restModeActive || ((snap.chargePct.flatMap { $0.isFinite ? $0 : nil } ?? 100.0) < 36.0)
        let unlocked = PondLandmarkId.allCases.filter { landmarks[$0]?.isUnlocked == true }
        let swimming = isGooseSwimmingAt(state.gooseX, state.gooseY, sailingPierUnlocked: pierUnlocked)
        var s = state

        // ~30 % chance to paddle across open water (not while resting on low Charge)
        if !lowChargeOrRest && uChoice < 0.30 {
            let wp = coveSwimWaypoints[min(max((uSub * Double(coveSwimWaypoints.count)).kotlinToInt, 0), coveSwimWaypoints.count - 1)]
            s.targetX = wp.0
            s.targetY = wp.1
            s.facingDir = facing(wp.0 - state.gooseX, state.facingDir)
            s.mode = .swimCove
            s.modeTicksRemaining = 24
            s.activeLoop = .waddle
            s.isSwimming = swimming
            return s
        }

        // Weighted landmark choice once at least one is unlocked
        if !unlocked.isEmpty && uChoice < 0.82 {
            var totalWeight = 0.0
            var weights = [Double](repeating: 0, count: unlocked.count)
            for (i, lm) in unlocked.enumerated() {
                var w = 1.0
                switch lm {
                case .espressoShack: if isAm || snap.caffeineActiveNowMg >= 25.0 { w *= 2.0 }
                case .moonShrine: if isNight { w *= 2.0 }
                case .cozyCampfire: if lowChargeOrRest || isNight { w *= 2.4 }
                case .sailingPier: if snap.sailingActiveNow || snap.verifiedTodayModalities.contains(.sailing) { w *= 1.9 }
                case .cedarTrack: if (snap.dayStrain ?? 0.0) >= 8.0 || !snap.verifiedTodayModalities.isEmpty { w *= 1.8 }
                case .labGreenhouse: if snap.activeTrial != nil { w *= 1.8 }
                }
                // Prefer another shoreline landmark over staying put
                if lm == state.nearLandmark && unlocked.count > 1 { w *= 0.35 }
                weights[i] = w
                totalWeight += w
            }
            var cursor = uSub * totalWeight
            var picked = unlocked[unlocked.count - 1]
            for i in unlocked.indices {
                cursor -= weights[i]
                if cursor <= 0.0 {
                    picked = unlocked[i]
                    break
                }
            }
            let slot = landmarks[picked]?.slot ?? picked.defaultSlot
            let dx = slot.standX - state.gooseX
            let dist = kotlinHypot(dx, slot.standY - state.gooseY)
            if dist <= 2.5 {
                let dwellMode: PondBehaviorMode = picked == .cozyCampfire ? .napByCampfire : .dwellAtLandmark
                s.mode = dwellMode
                s.modeTicksRemaining = 14
                s.activeLoop = resolveDwellLoop(dwellMode, picked, false, plan)
                s.nearLandmark = picked
                return s
            }
            let sprint = plan.state == .z4Z5Sprint
                || (picked == .cedarTrack && dist > sprintDistanceThreshold && (snap.chargePct ?? 0.0) >= 60.0)
            s.targetX = slot.standX
            s.targetY = slot.standY
            s.facingDir = facing(dx, state.facingDir)
            s.mode = .walkToLandmark
            s.modeTicksRemaining = 40
            s.activeLoop = sprint ? .z4Z5Sprint : .waddle
            s.isSwimming = swimming
            return s
        }

        // Shoreline patrol keeps a zero-landmark pond alive
        let wp = shorePatrolWaypoints[min(max((uSub * Double(shorePatrolWaypoints.count)).kotlinToInt, 0), shorePatrolWaypoints.count - 1)]
        let dx = wp.0 - state.gooseX
        let dist = kotlinHypot(dx, wp.1 - state.gooseY)
        if dist <= 2.5 {
            s.mode = .perchIdle
            s.modeTicksRemaining = 10
            s.activeLoop = resolveDwellLoop(.perchIdle, state.nearLandmark, false, plan)
            return s
        }
        s.targetX = wp.0
        s.targetY = wp.1
        s.facingDir = facing(dx, state.facingDir)
        s.mode = .walkToLandmark
        s.modeTicksRemaining = 36
        s.activeLoop = plan.state == .z4Z5Sprint ? .z4Z5Sprint : .waddle
        s.isSwimming = swimming
        return s
    }
}
