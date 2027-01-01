// `twin/GooseTwinStateMachine.kt` (`SM-25`): the `P0..P8` priority ladder with Schmitt latches, dwell locks, honest
// `OFF_WRIST` refusal, the Bateman bedtime-caffeine collision, orthogonal confounder prop stacking and the `HONK_JUMP`
// impulse. Pure: no wall clock, no globals. Kotlin `Long` arithmetic wraps, so the elapsed-time sums use `&-`.

/// Immutable machine memory carried between evaluations.
public struct TwinMachineMemory: Sendable, Hashable {
    public var committedState: TwinStateId
    public var stateEnteredAtMs: Int64
    public var committedBackdrop: TwinBackdropId
    public var z4AboveSinceMs: Int64?
    public var z4BelowSinceMs: Int64?
    public var opticalLockSinceMs: Int64?
    public var caffeinePeakLatch: Bool
    public var espressoPropLatch: Bool
    public var wiredEyeLatch: Bool
    public var lowChargeLoafLatch: Bool
    public var postMealLatch: Bool
    public var greenWaddleLatch: Bool
    public var lastHonkImpulseId: Int64
    public var honkStartedAtMs: Int64

    public init(committedState: TwinStateId = .idlePerch, stateEnteredAtMs: Int64 = 0, committedBackdrop: TwinBackdropId = .dayCove,
                z4AboveSinceMs: Int64? = nil, z4BelowSinceMs: Int64? = nil, opticalLockSinceMs: Int64? = nil,
                caffeinePeakLatch: Bool = false, espressoPropLatch: Bool = false, wiredEyeLatch: Bool = false,
                lowChargeLoafLatch: Bool = false, postMealLatch: Bool = false, greenWaddleLatch: Bool = false,
                lastHonkImpulseId: Int64 = 0, honkStartedAtMs: Int64 = -10_000) {
        self.committedState = committedState
        self.stateEnteredAtMs = stateEnteredAtMs
        self.committedBackdrop = committedBackdrop
        self.z4AboveSinceMs = z4AboveSinceMs
        self.z4BelowSinceMs = z4BelowSinceMs
        self.opticalLockSinceMs = opticalLockSinceMs
        self.caffeinePeakLatch = caffeinePeakLatch
        self.espressoPropLatch = espressoPropLatch
        self.wiredEyeLatch = wiredEyeLatch
        self.lowChargeLoafLatch = lowChargeLoafLatch
        self.postMealLatch = postMealLatch
        self.greenWaddleLatch = greenWaddleLatch
        self.lastHonkImpulseId = lastHonkImpulseId
        self.honkStartedAtMs = honkStartedAtMs
    }
}

public struct TwinMachineStep: Sendable, Hashable {
    public var memory: TwinMachineMemory
    public var plan: TwinRenderPlan
}

public enum GooseTwinStateMachine {
    public static func evaluate(_ prev: TwinMachineMemory, _ snap: GooseTwinSignalSnapshot) -> TwinMachineStep {
        typealias S = SchmittHysteresisResolver
        let nowMs = snap.monotonicElapsedMs

        // 1. Sustained cardiac and optical timers (reset on backward clock skew)
        let bpm = snap.liveBpm
        // Without zones there is no zone judgement: no rate is in zone 4, and no chosen target zone counts.
        let z4 = snap.z4ThresholdBpm
        let z4AboveSince: Int64? = if let bpm, let z4, bpm >= z4 { prev.z4AboveSinceMs.flatMap { $0 <= nowMs ? $0 : nil } ?? nowMs } else { nil }
        let z4BelowSince: Int64? = if z4 == nil || bpm == nil || bpm! <= z4! - S.z4ExitDeltaBpm { prev.z4BelowSinceMs.flatMap { $0 <= nowMs ? $0 : nil } ?? nowMs } else { nil }
        let opticalSince: Int64? = snap.wearStatus != .offWrist && (bpm != nil || snap.wearStatus == .scored)
            ? (prev.opticalLockSinceMs.flatMap { $0 <= nowMs ? $0 : nil } ?? nowMs) : nil

        // 2. Asymmetric Schmitt latches
        let maxNightCaff = kotlinMax(snap.caffeineActiveNowMg, snap.caffeineAtBedtimeMg)
        let inNightBand = S.isInNightPreBedWindow(localMinuteOfDay: snap.localMinuteOfDay,
                                                  plannedBedtimeMinuteOfDay: snap.plannedBedtimeMinuteOfDay,
                                                  inSleepWindow: snap.inSleepWindow)
        let wiredLatch = inNightBand && S.high(prev.wiredEyeLatch, maxNightCaff, S.wiredCaffEnterMg, S.wiredCaffExitMg)
        let caffPeakLatch = S.high(prev.caffeinePeakLatch, snap.caffeineActiveNowMg, S.peakCaffEnterMg, S.peakCaffExitMg)
        let espressoLatch = S.high(prev.espressoPropLatch, snap.caffeineActiveNowMg, S.espressoPropEnterMg, S.espressoPropExitMg)
        let finiteChargePct = snap.chargePct.flatMap { $0.isFinite ? $0 : nil }
        let lowChargeLatch = S.low(prev.lowChargeLoafLatch, finiteChargePct, S.lowChargeEnterPct, S.lowChargeExitPct)
        let greenChargeLatch = S.high(prev.greenWaddleLatch, finiteChargePct ?? 0.0, S.greenChargeEnterPct, S.greenChargeExitPct)
        let mealElapsedSec = snap.lastMealEpochSec.map { snap.wallEpochSec &- $0 }
        let mealLatch = S.schmittMealElapsed(prev: prev.postMealLatch, elapsedSec: mealElapsedSec)

        // 3. Candidate state on the P0..P8 ladder
        let offWristActive: Bool
        if snap.wearStatus == .offWrist {
            offWristActive = true
        } else if prev.committedState == .offWrist {
            let relocked = snap.wearStatus == .scored || (opticalSince.map { nowMs &- $0 >= S.opticalRelockMs } ?? false)
            offWristActive = !relocked
        } else {
            offWristActive = false
        }

        let zone = snap.activeWorkoutZone ?? 0
        let z4Active: Bool
        if z4 == nil {
            z4Active = false
        } else if prev.committedState == .z4Z5Sprint {
            let exited = zone < 4 && (z4BelowSince.map { nowMs &- $0 >= S.z4ExitSustainMs } ?? false)
            z4Active = !exited
        } else {
            z4Active = zone >= 4 || (z4AboveSince.map { nowMs &- $0 >= S.z4EnterSustainMs } ?? false)
        }

        let breathActive = snap.breathPacerActive || (snap.lastBreathCompletedEpochSec.map {
            let d = snap.wallEpochSec &- $0
            return d >= 0 && d < S.breathLingerMaxSec
        } ?? false)

        let loafActive = snap.restModeActive || snap.inSleepWindow || lowChargeLatch
        let sailedEarlierToday = snap.verifiedTodayModalities.contains(.sailing)
        let sailingStateActive = snap.sailingActiveNow || (sailedEarlierToday && !wiredLatch && !loafActive)

        let rawTargetState: TwinStateId =
            offWristActive ? .offWrist
            : z4Active ? .z4Z5Sprint
            : breathActive ? .breathworkFloat
            : sailingStateActive ? .sailingRegatta
            : wiredLatch ? .batemanWiredEye
            : loafActive ? .sleepLoaf
            : mealLatch ? .postMealPeckGulp
            : caffPeakLatch ? .caffeinePeak
            : .idlePerch

        // 4. Minimum dwell lock
        let settledState = S.resolveDwellLockedState(current: prev.committedState, rawTarget: rawTargetState,
                                                     stateEnteredAtMs: prev.stateEnteredAtMs, nowMs: nowMs)
        let nextStateEnteredAt = settledState != prev.committedState || nowMs < prev.stateEnteredAtMs ? nowMs : prev.stateEnteredAtMs

        // 5. HONK_JUMP tap impulse and refractory gate
        let tapRequested = snap.honkTapImpulseId > prev.lastHonkImpulseId
        let sinceLastHonk = nowMs &- prev.honkStartedAtMs
        let refractoryClear = sinceLastHonk < 0 || sinceLastHonk >= S.honkRefractoryMs
        let triggerNewHonk = tapRequested && refractoryClear
        let honkStartedAt = triggerNewHonk ? nowMs : (sinceLastHonk < 0 ? nowMs &- S.honkDurationMs : prev.honkStartedAtMs)
        let honkElapsed = nowMs &- honkStartedAt
        let inHonkBurst = honkElapsed >= 0 && honkElapsed < S.honkDurationMs

        let baseLoop = resolveCoreLoop(settledState, snap, greenChargeLatch)
        let honkBurstActive = inHonkBurst && settledState != .offWrist
        let finalLoop: CoreLoopId = honkBurstActive ? .honkJump : baseLoop

        let piezoCue: PiezoCueId? = !triggerNewHonk ? nil
            : settledState == .offWrist ? .offWristSadHonk
            : caffPeakLatch || settledState == .batemanWiredEye ? .espressoDoubleHonk
            : settledState == .sleepLoaf ? .sleepyLoafMurmur
            : .classicHonk

        // 6. Backdrop with 15-minute solar hysteresis
        let backdrop = S.resolveBackdropWithHysteresis(prev: prev.committedBackdrop, localMinuteOfDay: snap.localMinuteOfDay,
                                                       sailingStateActive: settledState == .sailingRegatta,
                                                       sleepOrRestActive: settledState == .sleepLoaf || settledState == .batemanWiredEye)

        // 7. Six-socket rig, eye-bridge overlay, confounder detector
        let rig = resolveSocketsAndConfounders(snap, settledState, espressoLatch, mealLatch,
                                               settledState == .sailingRegatta || snap.sailingActiveNow || sailedEarlierToday)

        // 8. Frame period (0 while OFF_WRIST and during the 14 s IDLE_PERCH stillness latch)
        let framePeriodMs: Int64
        switch finalLoop {
        case .offWristSignpost: framePeriodMs = 0
        case .idlePerch:
            let phase = (nowMs &- nextStateEnteredAt).coerceAtLeast(0) % S.idleCycleMs
            framePeriodMs = phase < S.idlePerchStillMs ? 0 : 250
        case .waddle: framePeriodMs = settledState == .caffeinePeak || caffPeakLatch ? 166 : 200
        default: framePeriodMs = finalLoop.defaultFramePeriodMs
        }

        let trialActive = snap.activeTrial?.isInActiveInterventionPhase == true
        let accentRole: TwinSignalAccentRole =
            trialActive && rig.hasConfounderStack ? .warningAmber
            : trialActive ? .labMint
            : settledState == .z4Z5Sprint ? .strainCobalt
            : settledState == .breathworkFloat || settledState == .sleepLoaf ? .sleepSlate
            : finiteChargePct != nil ? .recoveryTier
            : .noneCopperOnly

        let nextMem = TwinMachineMemory(
            committedState: settledState, stateEnteredAtMs: nextStateEnteredAt, committedBackdrop: backdrop,
            z4AboveSinceMs: z4AboveSince, z4BelowSinceMs: z4BelowSince, opticalLockSinceMs: opticalSince,
            caffeinePeakLatch: caffPeakLatch, espressoPropLatch: espressoLatch, wiredEyeLatch: wiredLatch,
            lowChargeLoafLatch: lowChargeLatch, postMealLatch: mealLatch, greenWaddleLatch: greenChargeLatch,
            lastHonkImpulseId: max(prev.lastHonkImpulseId, snap.honkTapImpulseId), honkStartedAtMs: honkStartedAt)

        return TwinMachineStep(memory: nextMem, plan: TwinRenderPlan(
            state: settledState, species: snap.cosmetics.species, loop: finalLoop, backdrop: backdrop, framePeriodMs: framePeriodMs,
            sockets: rig.sockets, eyeOverlay: rig.eyeOverlay, stackedProps: rig.stackedProps, signalAccent: accentRole,
            detectedConfounderToFlag: rig.unloggedConfounder, hasConfounderStack: rig.hasConfounderStack,
            piezoCueOnTransition: piezoCue, honkBurstActive: honkBurstActive))
    }

    private static func resolveCoreLoop(_ state: TwinStateId, _ snap: GooseTwinSignalSnapshot, _ greenChargeLatch: Bool) -> CoreLoopId {
        switch state {
        case .offWrist: .offWristSignpost
        case .z4Z5Sprint: .z4Z5Sprint
        case .breathworkFloat: .breathworkFloat
        case .sailingRegatta: .waddle
        case .batemanWiredEye: .batemanWiredEye
        case .sleepLoaf: .sleepLoaf
        case .postMealPeckGulp: .postMealPeckGulp
        case .caffeinePeak: .waddle
        case .idlePerch: snap.activeWorkoutModality != nil || greenChargeLatch ? .waddle : .idlePerch
        }
    }

    private struct RigAssembly {
        var sockets: [SocketSlot: TwinPropId]
        var eyeOverlay: TwinPropId?
        var stackedProps: Set<TwinPropId>
        var unloggedConfounder: ConfounderType?
        var hasConfounderStack: Bool
    }

    private static func resolveSocketsAndConfounders(_ snap: GooseTwinSignalSnapshot, _ state: TwinStateId, _ espressoLatch: Bool,
                                                     _ mealLatch: Bool, _ sailingContext: Bool) -> RigAssembly {
        if state == .offWrist {
            return RigAssembly(sockets: [:], eyeOverlay: nil, stackedProps: [], unloggedConfounder: nil, hasConfounderStack: false)
        }

        var out: [SocketSlot: TwinPropId] = [:]
        let c = snap.cosmetics
        let finiteChargePct = snap.chargePct.flatMap { $0.isFinite ? $0 : nil } ?? 0.0
        let finiteDayStrain = snap.dayStrain.flatMap { $0.isFinite ? $0 : nil } ?? 0.0
        let awake01to05 = !snap.inSleepWindow && (60...299).contains(snap.localMinuteOfDay)
        let trialActive = snap.activeTrial?.isInActiveInterventionPhase == true
        let modalities = snap.verifiedTodayModalities

        // Acute protocol confounder detector for active N-of-1 trials
        var unloggedConfounder: ConfounderType?
        if trialActive {
            let already = snap.activeTrial?.loggedConfoundersToday ?? []
            let minutesToBed = ((snap.plannedBedtimeMinuteOfDay - snap.localMinuteOfDay) + 1440) % 1440
            let lateMealRisk = mealLatch && (0...120).contains(minutesToBed)
            if snap.feverFlagged && !already.contains(.fever) {
                unloggedConfounder = .fever
            } else if snap.ethanolActiveDuringSleep && !already.contains(.alcohol) {
                unloggedConfounder = .alcohol
            } else if lateMealRisk && !already.contains(.lateMeal) {
                unloggedConfounder = .lateMeal
            } else if finiteDayStrain >= 16.5 && !already.contains(.extremeStrain) {
                unloggedConfounder = .extremeStrain
            }
        }

        let hasConfounderStack = trialActive
            && (unloggedConfounder != nil || awake01to05 || (snap.localMinuteOfDay >= 1080 && snap.caffeineAtBedtimeMg >= 50.0))

        // Eye-bridge overlay stacks beneath crown hats (never duplicated into sockets[HEAD])
        let eyeOverlay: TwinPropId? =
            trialActive ? .labGoggles
            : finiteChargePct >= SchmittHysteresisResolver.greenChargeEnterPct && (480...1080).contains(snap.localMinuteOfDay) && c.isUnlocked(.polarizedYachtShades)
                ? .polarizedYachtShades : nil

        // HEAD: 01:42 headlamp > sprint/high-strain sweatband > modality hat > sleep cap > crown > pinned
        var headItem: TwinPropId?
        if awake01to05 {
            headItem = .miningHeadlamp0142
        } else if state == .z4Z5Sprint || finiteDayStrain >= 14.5 {
            headItem = .terrySweatband
        } else if modalities.contains(.triathlon) && c.isUnlocked(.triAeroHelmet) {
            headItem = .triAeroHelmet
        } else if sailingContext && state != .sleepLoaf && state != .batemanWiredEye && c.isUnlocked(.captainsHat) {
            headItem = .captainsHat
        } else if state == .sleepLoaf && c.isUnlocked(.sleepCap) {
            headItem = .sleepCap
        } else if snap.latestFalsifiedTrialId != nil && c.isUnlocked(.tinfoilNootropicCrown) {
            headItem = .tinfoilNootropicCrown
        } else if let pin = c.pinnedHeadOverride, pin.primarySocket == .head, !pin.isEyeBridgeOverlay, c.isUnlocked(pin) {
            headItem = pin
        }
        if let headItem { out[.head] = headItem }

        // BEAK: espresso PK > post-meal sourdough > strength kettlebell > chimera mad lab
        var beakItem: TwinPropId?
        if espressoLatch || state == .batemanWiredEye || state == .caffeinePeak {
            beakItem = .mokaEspressoPot
        } else if state == .postMealPeckGulp {
            beakItem = .sourdoughLoaf
        } else if modalities.contains(.strength) && c.isUnlocked(.tinyKettlebell) {
            beakItem = .tinyKettlebell
        } else if snap.chimeraSecondary == .madLab {
            beakItem = .mokaEspressoPot
        }
        if let beakItem { out[.beak] = beakItem }

        // BACK: rest/sleep blanket > Occam's razor crest > cycling drafting cape
        var backItem: TwinPropId?
        if state == .sleepLoaf || state == .batemanWiredEye || snap.restModeActive {
            backItem = .knittedBayerBlanket
        } else if snap.latestFalsifiedTrialId != nil && c.isUnlocked(.occamsRazorCrest) {
            backItem = .occamsRazorCrest
        } else if modalities.contains(.cycling) && c.isUnlocked(.draftingTuckCape) {
            backItem = .draftingTuckCape
        }
        if let backItem { out[.back] = backItem }

        // FEET: carbon running shoes when running is active or verified today
        if (snap.activeWorkoutModality == .running || modalities.contains(.running)) && c.isUnlocked(.carbonRunningShoes) {
            out[.feet] = .carbonRunningShoes
        }

        // MOUNT: tacking dinghy > road bicycle > campfire chair (rest mode) > pinned
        var mountItem: TwinPropId?
        if state == .sailingRegatta && c.isUnlocked(.tackingDinghyMount) {
            mountItem = .tackingDinghyMount
        } else if (modalities.contains(.cycling) || modalities.contains(.triathlon)) && c.isUnlocked(.pixelRoadBicycle)
                    && state != .sleepLoaf && state != .batemanWiredEye {
            mountItem = .pixelRoadBicycle
        } else if snap.restModeActive && c.isUnlocked(.campfireChair) {
            mountItem = .campfireChair
        } else if let pin = c.pinnedMountOverride, pin.primarySocket == .mount, c.isUnlocked(pin) {
            mountItem = pin
        }
        if let mountItem { out[.mount] = mountItem }

        // AURA: coach bubble / confounder alert > sprint speed lines > sailing spray > strength chalk
        var auraItem: TwinPropId?
        if snap.hasUnseenCoachCue || hasConfounderStack {
            auraItem = .coachPeekBubble
        } else if state == .z4Z5Sprint && c.isUnlocked(.speedLinesAura) {
            auraItem = .speedLinesAura
        } else if state == .sailingRegatta && c.isUnlocked(.seaSprayAura) {
            auraItem = .seaSprayAura
        } else if modalities.contains(.strength) && c.isUnlocked(.chalkClapAura) {
            auraItem = .chalkClapAura
        }
        if let auraItem { out[.aura] = auraItem }

        var stacked = Set(out.values)
        if let eyeOverlay { stacked.insert(eyeOverlay) }
        return RigAssembly(sockets: out, eyeOverlay: eyeOverlay, stackedProps: stacked, unloggedConfounder: unloggedConfounder,
                           hasConfounderStack: hasConfounderStack)
    }
}
