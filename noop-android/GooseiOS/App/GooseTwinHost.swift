import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics

/// The Silly Goose's host (`GooseTwinTodayHost.kt`): steps `GooseTwinStateMachine` from Today's numbers, dresses the
/// dial and the Pocket Pond from the plan, counts honk impulses, and steps `GoosePondWorldEngine` while the pond is open.
/// Pure engines, so the per-tap work is microseconds and stays on the main actor with the views it drives.
@MainActor
final class GooseTwinHost {
    struct Context: Sendable {
        var rmssdBaseline: Double?
        var rhrBaseline: Double?
        var lastMeal: GooseFoodEntry?
        var trial: TwinTrialContext?
        var activeSleep: GooseSpan?
        /// Where zone 4 starts, from the core's zones. Nil without zones: the goose then makes no zone judgement.
        var zone4Bpm: Int?
    }

    let dial = GooseTwinDialModel()
    let pond = GoosePondSceneModel()

    private var memory = TwinMachineMemory()
    private var impulse: Int64 = 0
    private(set) var plan: TwinRenderPlan?
    private(set) var signal: GooseTwinSignalSnapshot?
    private var today: TodaySnapshot?
    private var context = Context()
    private var calibration: GooseCalibrationStatus?
    private var sleepWindow: GooseSpan?
    private var bpm: Int?
    private var lastCardiacAt: Int64?
    /// How long a live heart rate stands: the core's one limit.
    private static let cardiacMaxAgeMs = Int64(LiveReading.maxAge * 1_000)
    private var wear: TwinWearStatus = .unscoredOther
    private var isDemo = false
    /// The bundle's day is over: its own numbers, with no live heart rate and no running clock.
    private var isPastDay = false
    private var timeZone: TimeZone?
    private var snapshotUptime: Int64 = 0
    private var deadline: Task<Void, Never>?
    private var scheduledAt: Int64?
    private(set) var scrubEpochSec: Int64?
    private(set) var redrawCount = 0
    private var landmarks: [PondLandmarkId: PondLandmarkStatus] = [:]
    private var world: PondWorldState?
    /// Fixed seed: the cameo roll is deterministic per install and per demo run.
    private let vaultSeed = GoosePondWorldEngine.parseVaultSeed("60075e")
    private let clockStart = ProcessInfo.processInfo.systemUptime

    private var monotonicMs: Int64 { Int64((ProcessInfo.processInfo.systemUptime - clockStart) * 1000) }

    /// New Today numbers: re-evaluate the machine and redress the dial and the pond.
    func update(today: TodaySnapshot) {
        self.today = today
        snapshotUptime = monotonicMs
        landmarks = Dictionary(uniqueKeysWithValues: today.twin.landmarks.map {
            ($0.id, PondLandmarkStatus(id: $0.id, slot: $0.slot, tier: $0.tier, metricSummary: "", plaqueCopy: ""))
        })
        step()
    }

    func update(bundle: GooseSnapshotBundle) {
        let demo = bundle.mode == .demo
        if isDemo != demo {
            memory = TwinMachineMemory()
            bpm = nil
            lastCardiacAt = nil
            wear = .unscoredOther
        }
        isDemo = demo
        isPastDay = bundle.isPastDay
        timeZone = bundle.timeZone
        context = bundle.twinContext ?? Context()
        calibration = bundle.calibration
        sleepWindow = context.activeSleep
        if sleepWindow == nil, let prior = bundle.inputs.today.mainNight {
            let bedtime = bundle.today.bedtimeEpochSec
            let duration = prior.endEpochSec - prior.startEpochSec
            if duration > 0 {
                sleepWindow = GooseSpan(startEpochSec: bedtime, endEpochSec: bedtime + duration)
            }
        }
        update(today: bundle.today)
    }

    func cardiacSample(_ bpm: Int?, wear: TwinWearStatus, at time: Int64? = nil) {
        guard !isDemo else { return }
        self.bpm = bpm.flatMap { (25...240).contains($0) ? $0 : nil }
        lastCardiacAt = self.bpm == nil ? nil : time ?? monotonicMs
        self.wear = wear
        step(at: time)
    }

    /// The dial's honk handler (D47-1): steps the machine with a new impulse and applies the post-tap plan before the
    /// dial resolves its honk cue from it.
    func honk() {
        impulse += 1
        step()
    }

    /// Drives Twin focus, gaze, and readout to `epochSec` while scrubbing the 24h dial, or resets to live focus on `nil`.
    func setScrubEpochSec(_ epochSec: Int64?) {
        guard scrubEpochSec != epochSec else { return }
        scrubEpochSec = epochSec
        step()
    }

    private func step(at time: Int64? = nil) {
        let instant = time ?? monotonicMs
        if let lastCardiacAt, instant - lastCardiacAt >= Self.cardiacMaxAgeMs {
            bpm = nil
            self.lastCardiacAt = nil
        }
        let elapsed: Int64 = isDemo || isPastDay ? 0 : max(0, instant - snapshotUptime) / 1000
        let wallEpoch = scrubEpochSec ?? (today.map { $0.nowEpochSec + elapsed })
        let scrubbedCaffeineMg = scrubEpochSec.flatMap { epoch in today.flatMap { Self.caffeineActiveMg(at: epoch, today: $0) } }
        guard let today, let snap = Self.signal(today, monotonicMs: instant, impulse: impulse, context: context,
                                                liveBpm: isPastDay ? nil : bpm, wear: isPastDay ? .unscoredOther : wear, sleepWindow: sleepWindow,
                                                wallEpochSec: wallEpoch, timeZone: timeZone,
                                                caffeineActiveOverrideMg: scrubbedCaffeineMg) else { return }
        let next = GooseTwinStateMachine.evaluate(memory, snap)
        memory = next.memory
        if time == nil { scheduleCardiacTransition(from: instant) }
        let previous = plan
        plan = next.plan
        signal = snap
        let rim = Self.rimRole(next.plan.signalAccent, recoveryPct: today.metrics.recoveryPct)
        let focusGaze = Self.resolveFocusGaze(scrubEpochSec: scrubEpochSec, today: today, context: context)
        if previous?.state != next.plan.state || previous?.loop != next.plan.loop || previous?.sockets != next.plan.sockets
            || previous?.eyeOverlay != next.plan.eyeOverlay || dial.rimRole != rim
            || dial.gazeX != focusGaze.x || dial.gazeY != focusGaze.y {
            redrawCount += 1
            dial.apply(next.plan)
            dial.rimRole = rim
            dial.gazeX = focusGaze.x
            dial.gazeY = focusGaze.y
        }
        if dial.transitionCue != next.plan.piezoCueOnTransition { dial.transitionCue = next.plan.piezoCueOnTransition }
        // Keep the readout stable within the same physiological state. The trace still contains each measured bpm.
        var readoutSignals = TwinStateReadout.Signals(snap)
        readoutSignals.heartRateBpm = nil
        let readout = isPastDay ? .pastDay(readoutSignals)
            : calibration?.twinReadout(isPastDay: false, liveState: next.plan.state, signals: readoutSignals)
                ?? TwinStateReadout.live(next.plan.state, readoutSignals)
        if dial.stateLabel != readout.accessibilityLabel { dial.stateLabel = readout.accessibilityLabel }
        let whisper = GooseTwinComboWhisper.compile(snap, next.plan)
        if dial.comboWhisperText != whisper { dial.comboWhisperText = whisper }
        if previous != next.plan { pond.plan = next.plan }
        if pond.landmarks != landmarks { pond.landmarks = landmarks }
        let night = GoosePondWorldEngine.isNightBackdrop(snap, next.plan)
        if pond.isNight != night { pond.isNight = night }
        let ecology = GoosePondWorldEngine.resolveEcologyTier(snap)
        if pond.ecology != ecology { pond.ecology = ecology }
        let animation = GooseTwinAtlasMapping.anim(next.plan.loop)
        if pond.gooseAnim != animation { pond.gooseAnim = animation }
    }

    func cardiacClockTick(at instant: Int64) { step(at: instant) }

    func cardiacDeadline(after instant: Int64) -> Int64? {
        let next: Int64?
        if memory.committedState == .z4Z5Sprint {
            let exit = memory.z4BelowSinceMs.map { $0 + SchmittHysteresisResolver.z4ExitSustainMs }
            next = exit.map { max($0, memory.stateEnteredAtMs + TwinStateId.z4Z5Sprint.minDwellMs) }
        } else if memory.committedState == .offWrist {
            next = memory.opticalLockSinceMs.map { $0 + SchmittHysteresisResolver.opticalRelockMs }
        } else {
            next = memory.z4AboveSinceMs.map { $0 + SchmittHysteresisResolver.z4EnterSustainMs }
        }
        return [next, lastCardiacAt.map { $0 + Self.cardiacMaxAgeMs }].compactMap { $0 }.filter { $0 > instant }.min()
    }

    private func scheduleCardiacTransition(from instant: Int64) {
        let future = cardiacDeadline(after: instant)
        guard future != scheduledAt else { return }
        deadline?.cancel()
        scheduledAt = future
        guard let future else { return }
        deadline = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(future - instant))
            guard !Task.isCancelled else { return }
            self?.step()
        }
    }

    // MARK: Pond

    /// Called when the pond opens; the goose enters at Today's keyhole.
    func enterPond() {
        guard let plan, let signal else { return }
        let start = GoosePondWorldEngine.initialState(signal, plan, landmarks, vaultSeed: vaultSeed)
        world = start
        pond.apply(world: start)
    }

    /// One 200 ms world tick (`GoosePondWorldEngine.step`).
    func pondTick() {
        guard let plan, let signal, let world else { return }
        let next = GoosePondWorldEngine.step(world, signal, plan, landmarks, vaultSeed: vaultSeed)
        self.world = next
        pond.apply(world: next)
    }

    /// A pond tap's outcome: the new world plus the piezo cue the engine chose.
    func pondTap(_ outcome: (PondWorldState, TwinRenderPlan, [PondLandmarkId: PondLandmarkStatus]) -> PondTapOutcome) -> GoosePiezoPatch? {
        guard let plan, let world else { return nil }
        let result = outcome(world, plan, landmarks)
        self.world = result.state
        pond.apply(world: result.state)
        return GooseTwinPiezoCue.patch(result.piezoCue)
    }

    func tapPondGoose() -> GoosePiezoPatch? { pondTap { w, p, _ in GoosePondWorldEngine.tapGoose(w, p) } }
    func tapPondCameo() -> GoosePiezoPatch? { pondTap { w, _, _ in GoosePondWorldEngine.tapCameo(w) } }

    func tapPondLandmark(_ id: PondLandmarkId) -> GoosePiezoPatch? {
        guard let signal else { return nil }
        pond.focusedLandmark = id
        return pondTap { w, p, l in GoosePondWorldEngine.tapLandmark(w, id, signal, p, l) }
    }

    // MARK: Signal

    /// Resolves bounded Twin focus gaze (`x` in `-2...2`, `y` in `-1...1`) from active 24h dial scrub epoch.
    static func resolveFocusGaze(scrubEpochSec: Int64?, today: TodaySnapshot, context: Context) -> (x: Int, y: Int) {
        guard let scrubEpochSec else { return (0, 0) }
        let frac = min(max(Double(scrubEpochSec - today.streamWindowStartEpochSec) / 86_400.0, 0), 1)
        let x = min(max(Int(((frac - 0.5) * 4.6).rounded()), -2), 2)
        let nearMeal = context.lastMeal.map { abs(scrubEpochSec - $0.loggedAtEpochSec) <= 900 } ?? false
        let nearNadir = today.milestones.contains { $0.kind == .nadir && abs(scrubEpochSec - $0.epochSec) <= 900 }
        if nearMeal || nearNadir { return (x, 1) }
        let hasActiveChannel = today.channels.contains { channel in
            let values = channel.rawCanonicalSamples.values
            guard !values.isEmpty else { return false }
            let idx = min(values.count - 1, max(0, Int((frac * Double(values.count - 1)).rounded())))
            let val = values[idx]
            return val.isFinite && val > 0
        }
        return (x, hasActiveChannel ? -1 : 0)
    }

    private static func caffeineActiveMg(at wallEpochSec: Int64, today: TodaySnapshot) -> Double? {
        guard let caf = today.channels.first(where: { $0.compoundId.lowercased() == PkCompoundCatalog.caffeine.id.lowercased() }) else {
            return nil
        }
        let values = caf.rawCanonicalSamples.values
        guard !values.isEmpty else { return nil }
        let frac = min(max(Double(wallEpochSec - today.streamWindowStartEpochSec) / 86_400.0, 0), 1)
        let idx = min(values.count - 1, max(0, Int((frac * Double(values.count - 1)).rounded())))
        let val = Double(values[idx])
        return val.isFinite && val >= 0 ? val : nil
    }

    /// The machine's view of the day, from Today's snapshot only (no live strap telemetry here: honest nils).
    static func signal(_ today: TodaySnapshot, monotonicMs: Int64, impulse: Int64, context: Context = .init(),
                       liveBpm: Int? = nil, wear: TwinWearStatus = .unscoredOther,
                       sleepWindow: GooseSpan? = nil, wallEpochSec: Int64? = nil,
                       timeZone: TimeZone? = nil, caffeineActiveOverrideMg: Double? = nil) -> GooseTwinSignalSnapshot? {
        func minuteOfDay(_ epoch: Int64) -> Int {
            let localSeconds: Int64
            if let timeZone { localSeconds = epoch + Int64(timeZone.secondsFromGMT(for: Date(timeIntervalSince1970: Double(epoch)))) }
            else { localSeconds = epoch - today.streamWindowStartEpochSec }
            return Int((localSeconds % 86_400 + 86_400) % 86_400 / 60)
        }
        func finite(_ v: Double?) -> Double? { v.flatMap { $0.isFinite ? $0 : nil } }
        func mg(_ v: Double) -> Double { v.isFinite && v > 0 ? v : 0 }
        let m = today.metrics
        let wall = wallEpochSec ?? today.nowEpochSec
        return try? GooseTwinSignalSnapshot(
            monotonicElapsedMs: monotonicMs, wallEpochSec: wall, civilDateIso: today.dayIso,
            localMinuteOfDay: minuteOfDay(wall), plannedBedtimeMinuteOfDay: minuteOfDay(today.bedtimeEpochSec),
            inSleepWindow: sleepWindow.map { $0.startEpochSec <= wall && wall < $0.endEpochSec } ?? false,
            wearStatus: wear,
            chargePct: finite(m.recoveryPct), recoveryTier: finite(m.recoveryPct).map(recoveryTier),
            hrvRmssdMs: finite(m.hrvRmssdMs), hrvBaseline7dMs: context.rmssdBaseline,
            restingHrBpm: finite(m.restingHrBpm).flatMap { Int(exactly: $0.rounded()) }, rhrBaseline7dBpm: context.rhrBaseline,
            sleepMinutes: finite(m.sleepMinutes), dayStrain: finite(m.dayStrain),
            liveBpm: liveBpm, z4ThresholdBpm: context.zone4Bpm,
            caffeineActiveNowMg: mg(caffeineActiveOverrideMg ?? today.caffeine.activeNowMg),
            caffeineAtBedtimeMg: mg(today.caffeine.atBedtimeMg),
            lastMealEpochSec: context.lastMeal?.loggedAtEpochSec,
            lastMealKcal: finite(context.lastMeal?.kcal).flatMap { Int(exactly: $0.rounded()) },
            activeTrial: context.trial,
            honkTapImpulseId: impulse)
    }

    /// The core's Recovery band (`RecoveryScorer.band`), which judges the number as it is printed.
    static func recoveryTier(_ pct: Double) -> TwinRecoveryTier {
        switch RecoveryScorer.band(pct) {
        case "green": .high
        case "yellow": .medium
        default: .low
        }
    }

    /// `resolveTwinSignalColor`'s role for a plan accent.
    static func rimRole(_ accent: TwinSignalAccentRole, recoveryPct: Double?) -> TwinSignalRole {
        switch accent {
        case .recoveryTier:
            switch recoveryPct.flatMap({ $0.isFinite ? recoveryTier($0) : nil }) {
            case .high?: return .recoveryHigh
            case .low?: return .recoveryLow
            default: return .recoveryMid
            }
        case .labMint: return .labActive
        case .strainCobalt: return .strain
        case .sleepSlate: return .sleep
        case .warningAmber, .noneCopperOnly: return .copperWarning
        }
    }
}
