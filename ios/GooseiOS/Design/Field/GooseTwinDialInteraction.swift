import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI

// The Silly Goose's pure interaction rules (GooseTwinDialAperture.kt): combo taps, whispers, gesture bursts, the
// press state machine and prop placement. No SwiftUI state lives here, so every rule is unit-testable.

/// Timing constants of `GooseTwinDialAperture.kt:113-143`, in seconds where Kotlin uses milliseconds.
enum GooseTwinTiming {
    /// `HONK_BURST_FRAMES` x `HONK_FRAME_PERIOD_MS`.
    static let honkBurstFrames = 6
    static let honkFramePeriod = 0.125
    /// `IDLE_LIFE_TICK_MS`: blink / bob / mote drift.
    static let idleLifeTick = 1.6
    /// `IDLE_PERCH_LATCH_MS`, then `IDLE_MICRO_BURST_FRAMES` frames `IDLE_MICRO_BURST_PERIOD_MS` apart.
    static let idlePerchLatch = 14.0
    static let idleMicroBurstFrames = 5
    static let idleMicroBurstPeriod = 0.24
    /// `COMBO_TAP_WINDOW_MS` / `COMBO_TAP_TARGET_COUNT`.
    static let comboWindowMs: Int64 = 900
    static let comboTargetCount = 3
    /// `HONK_WHISPER_DURATION_MS`, `COMBO_WHISPER_DURATION_MS`.
    static let honkWhisper = 1.6
    static let comboWhisper = 1.8
    /// `CROUCH_ANTICIPATION_MS`, capped at half the long-press timeout as Kotlin does.
    static let crouchAnticipationMs: Int64 = 120
    /// The platform long-press timeout (`viewConfiguration.longPressTimeoutMillis`; UIKit's default is 0.5 s).
    static let longPressTimeoutMs: Int64 = 500
    static var crouchOnsetMs: Int64 { min(crouchAnticipationMs, max(longPressTimeoutMs / 2, 1)) }
    /// `HONK_WHISPER_TEXT`.
    static let honkWhisperText = "honk · Pocket Pond"
}

// MARK: - Combo

/// `recordComboTapAndCheckTrigger`: the third tap with at most 900 ms between consecutive taps fires a combo and
/// resets. Two `Int64`s, mutated in place: no allocation per tap.
struct GooseTwinComboTracker: Equatable, Sendable {
    private(set) var lastTapMs: Int64 = -1
    private(set) var count = 0

    mutating func record(nowMs: Int64, windowMs: Int64 = GooseTwinTiming.comboWindowMs,
                         targetCount: Int = GooseTwinTiming.comboTargetCount) -> Bool {
        let withinWindow = count > 0 && lastTapMs >= 0 && (0...windowMs).contains(nowMs - lastTapMs)
        let next = withinWindow ? count + 1 : 1
        if next >= targetCount {
            lastTapMs = -1
            count = 0
            return true
        }
        lastTapMs = nowMs
        count = next
        return false
    }
}

/// `compileDeadpanComboWhisper` without the 24 h scrub branch (`FieldFocusState` has no iOS port yet). Deadpan,
/// metric-grounded, never invents a number.
enum GooseTwinComboWhisper {
    static func compile(_ snapshot: GooseTwinSignalSnapshot?, _ plan: TwinRenderPlan) -> String {
        guard let snapshot else { return "honk · no live telemetry" }
        if plan.state == .offWrist || snapshot.wearStatus == .offWrist { return "off wrist · unscored" }
        func positive(_ v: Double?) -> Double? { v.flatMap { $0.isFinite && $0 > 0 ? $0 : nil } }
        func finite(_ v: Double?) -> Int? { v.flatMap { $0.isFinite ? kotlinRoundToInt($0) : nil } }
        let caffeine = positive(kotlinMaxOf(snapshot.caffeineActiveNowMg, snapshot.caffeineAtBedtimeMg)).map(kotlinRoundToInt)
        switch plan.state {
        case .z4Z5Sprint:
            if let bpm = snapshot.liveBpm { return "\(bpm) bpm · holding pace" }
            if let strain = positive(snapshot.dayStrain) { return "\(javaFixed1(strain)) strain · hot" }
            return "high output · active"
        case .batemanWiredEye, .caffeinePeak:
            return caffeine.map { "\($0) mg caff · wide awake" } ?? "caff active · alert"
        case .sleepLoaf:
            if let sleepMin = positive(snapshot.sleepMinutes).map(kotlinRoundToInt) { return "loaf · \(sleepMin / 60)h \(sleepMin % 60)m sleep" }
            if let rhr = snapshot.restingHrBpm { return "loaf · RHR \(rhr) bpm" }
            return "loaf · low gear"
        case .postMealPeckGulp:
            if let kcal = snapshot.lastMealKcal, kcal > 0 { return "digesting · \(kcal) kcal" }
            return "digesting · post-meal"
        case .breathworkFloat:
            return finite(snapshot.hrvRmssdMs).map { "0.1 Hz float · HRV \($0) ms" } ?? "0.1 Hz float · steady"
        case .idlePerch, .sailingRegatta, .offWrist:
            let rec = finite(snapshot.chargePct), hrv = finite(snapshot.hrvRmssdMs)
            let strain = positive(snapshot.dayStrain), rhr = snapshot.restingHrBpm
            if let rec, let hrv { return "\(rec)% · HRV \(hrv) ms" }
            if let rec, let strain { return "\(rec)% · \(javaFixed1(strain)) strain" }
            if let rec { return "\(rec)% · standing by" }
            if let hrv { return "HRV \(hrv) ms · standing by" }
            if let rhr { return "RHR \(rhr) bpm · standing by" }
            return "honk · no score yet"
        }
    }

    /// Kotlin `maxOf(a, b)` (`Math.max`): NaN when either side is NaN. Swift's `max` returns `a` when `b` is NaN.
    static func kotlinMaxOf(_ a: Double, _ b: Double) -> Double { a.isNaN || b.isNaN ? .nan : Swift.max(a, b) }

    /// Kotlin `Double.roundToInt()` (`Math.round`: half up).
    static func kotlinRoundToInt(_ x: Double) -> Int {
        guard x.isFinite else { return 0 }
        return Int(clamping: Int64((x + 0.5).rounded(.down)))
    }

    /// `String.format(Locale.US, "%.1f", x)`. `java.util.Formatter` rounds the shortest round-trip decimal digits
    /// (`FormattedFloatingDecimal.applyPrecision`) half up, so `12.25` is "12.3" and `0.15` is "0.2", where C's
    /// `printf` would round the binary value ("12.2", "0.1"). Swift's `description` gives the same shortest digits.
    static func javaFixed1(_ x: Double) -> String {
        guard x.isFinite else { return x.isNaN ? "NaN" : (x < 0 ? "-Infinity" : "Infinity") }
        let shortest = abs(x).description
        guard !shortest.contains("e"), let dot = shortest.firstIndex(of: ".") else {
            return String(format: "%.1f", locale: Locale(identifier: "en_US_POSIX"), x)
        }
        let fraction = shortest[shortest.index(after: dot)...]
        var tenths = (Int(shortest[..<dot]) ?? 0) * 10 + (fraction.first?.wholeNumberValue ?? 0)
        if fraction.count > 1, let next = fraction.dropFirst().first?.wholeNumberValue, next >= 5 { tenths += 1 }
        let text = "\(tenths / 10).\(tenths % 10)"
        return x < 0 && tenths != 0 ? "-" + text : text
    }
}

// MARK: - Bursts

/// The four gesture bursts `drawGestureParticlesAndRings` animates: honk sonar ring + note, combo feathers, pet
/// sparkles and the pond-door portal ripple.
enum GooseTwinBurst: Int, CaseIterable, Sendable {
    case sonar, feather, pet, portal

    /// `HONK_SONAR_DURATION_MS`, `COMBO_FEATHER_DURATION_MS`, `PET_BOUNCE_DURATION_MS`, `PORTAL_RIPPLE_DURATION_MS`.
    var duration: TimeInterval {
        switch self {
        case .sonar: 1.1
        case .feather: 0.52
        case .pet: 0.48
        case .portal: 0.36
        }
    }
}

/// A fixed pool of one start time per burst kind: re-triggering a burst restarts it (Kotlin `snapTo(0f)`), so the
/// pool never grows and drawing a frame allocates nothing.
struct GooseTwinBursts: Equatable, Sendable {
    private var starts: (Date?, Date?, Date?, Date?) = (nil, nil, nil, nil)

    static func == (a: Self, b: Self) -> Bool {
        a.starts.0 == b.starts.0 && a.starts.1 == b.starts.1 && a.starts.2 == b.starts.2 && a.starts.3 == b.starts.3
    }

    func start(_ burst: GooseTwinBurst) -> Date? {
        switch burst {
        case .sonar: starts.0
        case .feather: starts.1
        case .pet: starts.2
        case .portal: starts.3
        }
    }

    mutating func trigger(_ burst: GooseTwinBurst, at date: Date) { set(burst, date) }

    mutating func clear(_ burst: GooseTwinBurst) { set(burst, nil) }

    private mutating func set(_ burst: GooseTwinBurst, _ date: Date?) {
        switch burst {
        case .sonar: starts.0 = date
        case .feather: starts.1 = date
        case .pet: starts.2 = date
        case .portal: starts.3 = date
        }
    }

    /// The burst's `Animatable` value at `now`: `-1` when idle or finished (Kotlin `snapTo(-1f)`), else `0...1`
    /// through `LinearOutSlowInEasing`.
    func progress(_ burst: GooseTwinBurst, at now: Date) -> Float {
        guard let start = start(burst) else { return -1 }
        let t = now.timeIntervalSince(start) / burst.duration
        guard t >= 0, t < 1 else { return -1 }
        return Float(Self.linearOutSlowIn.value(at: t))
    }

    /// The latest instant any running burst ends; `nil` when none runs.
    var deadline: Date? {
        GooseTwinBurst.allCases.compactMap { b in start(b).map { $0.addingTimeInterval(b.duration) } }.max()
    }

    /// Compose `LinearOutSlowInEasing` = `CubicBezierEasing(0, 0, 0.2, 1)`.
    static let linearOutSlowIn = UnitCurve.bezier(startControlPoint: UnitPoint(x: 0, y: 0), endControlPoint: UnitPoint(x: 0.2, y: 1))
}

// MARK: - Press state machine

/// `handleTwinSpriteGestures`: one finger on the 120-pt sprite zone. A release is a tap; a horizontal stroke past the
/// slop is a pet rub; a vertical stroke hands the touch back to the scroll; with a pond door, holding 120 ms crouches
/// and holding the long-press timeout leaps into the pond.
struct GooseTwinPressTracker: Equatable, Sendable {
    static let dragSlop = 12.0

    enum Event: Equatable, Sendable { case crouch(Bool), petRub, tap, longPress }

    private(set) var isDown = false
    private(set) var crouched = false
    private(set) var petting = false
    private(set) var finished = false
    let hasLongPress: Bool

    init(hasLongPress: Bool) { self.hasLongPress = hasLongPress }

    mutating func down() {
        isDown = true
        crouched = false
        petting = false
        finished = false
    }

    /// The press has been held `elapsedMs`: crouch at the onset, leap at the long-press timeout.
    mutating func held(elapsedMs: Int64) -> [Event] {
        guard isDown, !finished, !petting, hasLongPress else { return [] }
        if elapsedMs >= GooseTwinTiming.longPressTimeoutMs {
            finished = true
            let wasCrouched = crouched
            crouched = false
            return wasCrouched ? [.crouch(false), .longPress] : [.longPress]
        }
        if elapsedMs >= GooseTwinTiming.crouchOnsetMs, !crouched {
            crouched = true
            return [.crouch(true)]
        }
        return []
    }

    mutating func moved(dx: Double, dy: Double, slop: Double) -> [Event] {
        guard isDown, !finished, !petting else { return [] }
        if abs(dx) > slop && abs(dx) > abs(dy) {
            petting = true
            return uncrouch() + [.petRub]
        }
        if abs(dy) > slop && abs(dy) > abs(dx) {
            finished = true
            return uncrouch()
        }
        return []
    }

    mutating func up() -> [Event] {
        guard isDown else { return [] }
        isDown = false
        defer { finished = true }
        if finished { return [] }
        return uncrouch() + (petting ? [] : [.tap])
    }

    /// The system took the touch (a scroll began): abort without a tap.
    mutating func cancel() -> [Event] {
        guard isDown else { return [] }
        isDown = false
        finished = true
        return uncrouch()
    }

    private mutating func uncrouch() -> [Event] {
        guard crouched else { return [] }
        crouched = false
        return [.crouch(false)]
    }
}

// MARK: - Atlas mapping and props

enum GooseTwinAtlasMapping {
    /// `toAtlasAnim`.
    static func anim(_ loop: CoreLoopId) -> TwinBaseAnim {
        switch loop {
        case .idlePerch: .idlePerch
        case .waddle: .waddle
        case .z4Z5Sprint: .z4Z5Sprint
        case .postMealPeckGulp: .postMealPeckGulp
        case .sleepLoaf: .sleepLoaf
        case .batemanWiredEye: .batemanWiredEye
        case .breathworkFloat: .breathworkFloat
        case .honkJump: .honkJump
        case .offWristSignpost: .offWristSignpost
        }
    }

    /// `toAtlasProp`.
    static func prop(_ id: TwinPropId) -> TwinProp {
        switch id {
        case .captainsHat: .captainsHat
        case .tackingDinghyMount: .tackingDinghy
        case .seaSprayAura: .seaSprayAura
        case .carbonRunningShoes: .carbonPlateShoes
        case .terrySweatband: .sweatband
        case .speedLinesAura: .speedLinesAura
        case .pixelRoadBicycle: .pixelRoadBicycle
        case .triAeroHelmet: .triAeroHelmet
        case .draftingTuckCape: .speedLinesAura
        case .tinyKettlebell: .tinyKettlebell
        case .chalkClapAura: .chalkClapAura
        case .knittedBayerBlanket: .knittedBlanket
        case .campfireChair: .campfireChair
        case .sleepCap: .sleepCap
        case .labGoggles: .labGoggles
        case .mokaEspressoPot: .mokaEspressoPot
        case .miningHeadlamp0142: .miningHeadlamp0142
        case .tinfoilNootropicCrown: .tinfoilCrown
        case .coachPeekBubble: .coachPeekBubble
        case .sourdoughLoaf: .sourdoughLoaf
        case .occamsRazorCrest: .popperMoltAura
        case .polarizedYachtShades: .polarizedShades
        }
    }

    /// The prop's tint role: its signal accent when the descriptor's signal bit is set, else copper.
    static func tintRole(_ prop: TwinProp) -> TwinSignalRole {
        GooseTwinAtlasLut.propUsesSignalAccent(prop) ? prop.signalRole : .copperWarning
    }

    /// `resolvePropLogicalOffset`: the prop's top-left in logical texels, relative to the 40 x 40 character cell.
    static func propOffset(_ prop: TwinProp, socketWord word: Int64, charX: Int = 0, charY: Int = 0) -> (x: Int, y: Int) {
        let beakX = GooseTwinAtlasLut.socketX(word, .beak), beakY = GooseTwinAtlasLut.socketY(word, .beak)
        let feetY = GooseTwinAtlasLut.socketY(word, .feet)
        switch prop {
        case .mokaEspressoPot: return (charX + max(28, beakX), charY + feetY - 15)
        case .sourdoughLoaf: return (charX + max(31, beakX), charY + feetY - 13)
        case .breadBolus: return (charX + beakX + 1, charY + beakY - 3)
        case .tinyKettlebell: return (charX - 10, charY + feetY - 19)
        case .microBarbell: return (charX - 16, charY + feetY - 18)
        default:
            let socket = GooseTwinAtlasLut.propSocket(prop)
            let sx = GooseTwinAtlasLut.socketX(word, socket), sy = GooseTwinAtlasLut.socketY(word, socket)
            let sz = GooseTwinAtlasLut.propSizePx(prop)
            let nudge = prop == .sleepCap && GooseTwinAtlasLut.headPitch(word) == GooseTwinAtlasLut.headPitchSleepLow ? -2 : 0
            return (charX + sx + prop.offsetX - sz / 2, charY + sy + prop.offsetY - sz / 2 + nudge)
        }
    }

    /// The rim pass order of `blitTwinMonolithQuads` (mount first, under the character, then back, feet, beak, head).
    static let rimSlotsAboveCharacter: [SocketSlot] = [.back, .feet, .beak, .head]

    /// `blitEquippedPropsInteger`'s props after the character, in draw order: socketed back, feet, beak and head, the
    /// eye overlay, the aura (never the coach peek bubble), then the state's own micro-prop.
    static func propsAboveCharacter(state: TwinStateId, sockets: [SocketSlot: TwinPropId], eyeOverlay: TwinPropId?) -> [TwinProp] {
        var out: [TwinProp] = []
        for slot in rimSlotsAboveCharacter { if let id = sockets[slot] { out.append(prop(id)) } }
        if let eyeOverlay { out.append(prop(eyeOverlay)) }
        let aura = sockets[.aura]
        if let aura, aura != .coachPeekBubble { out.append(prop(aura)) }
        switch state {
        case .sleepLoaf: out.append(.sleepZzzAura)
        case .breathworkFloat: out.append(.breathHaloAura)
        case .batemanWiredEye: out.append(.wiredEyeSpark)
        case .postMealPeckGulp: out.append(.breadBolus)
        case .z4Z5Sprint where aura == nil: out.append(.speedLinesAura)
        default: break
        }
        return out
    }

    /// `isAwakeEyeAnim`.
    static func isAwakeEye(_ anim: TwinBaseAnim) -> Bool {
        switch anim {
        case .idlePerch, .waddle, .z4Z5Sprint, .postMealPeckGulp, .honkJump, .chalkClap, .draftingTuck, .skipperCampPerch: true
        case .sleepLoaf, .batemanWiredEye, .breathworkFloat, .offWristSignpost: false
        }
    }
}

// MARK: - Piezo

/// Which piezo patch each Silly Goose gesture asks the host for (GooseTwinTodayHost.kt): honk by state
/// (`resolveHonkPiezoCue` + `fromCueId`), the combo and the pond leap chirp, a pet rub coos.
enum GooseTwinPiezoCue {
    static func honk(state: TwinStateId, transitionCue: PiezoCueId? = nil) -> GoosePiezoPatch {
        let cue: PiezoCueId = transitionCue ?? {
            switch state {
            case .offWrist: .offWristSadHonk
            case .caffeinePeak, .batemanWiredEye: .espressoDoubleHonk
            case .sleepLoaf: .sleepyLoafMurmur
            default: .classicHonk
            }
        }()
        return patch(cue)
    }

    static let combo = GoosePiezoPatch.unlockChirp
    static let pondLeap = GoosePiezoPatch.unlockChirp
    static let petRub = GoosePiezoPatch.happyCoo

    /// `GoosePiezoSynth.fromCueId`.
    static func patch(_ cue: PiezoCueId) -> GoosePiezoPatch {
        switch cue {
        case .classicHonk: .classicHonk
        case .espressoDoubleHonk: .espressoDoubleHonk
        case .sleepyLoafMurmur: .sleepyMurmur
        case .levelUpUnlockChirp: .unlockChirp
        case .gachaponCrankClick: .crankClick
        case .offWristSadHonk: .offWristHonk
        }
    }
}

// MARK: - Clock and pose

/// The dial's frame clock (`runApertureShutterLoop` + `runIdleLifePulseLoop`) as pure functions of elapsed time, so
/// a paused `TimelineView` and a running one agree on every frame.
enum GooseTwinClock {
    /// Loop ticks since `elapsed` 0. Idle perch latches: 14 s still, then 5 micro frames 240 ms apart, repeating.
    static func tick(_ anim: TwinBaseAnim, elapsed: TimeInterval) -> Int {
        guard elapsed > 0 else { return 0 }
        if anim == .idlePerch {
            let cycle = GooseTwinTiming.idlePerchLatch + Double(GooseTwinTiming.idleMicroBurstFrames) * GooseTwinTiming.idleMicroBurstPeriod
            let cycles = Int(elapsed / cycle)
            let into = elapsed - Double(cycles) * cycle - GooseTwinTiming.idlePerchLatch
            let micro = into < 0 ? 0 : min(Int(into / GooseTwinTiming.idleMicroBurstPeriod), GooseTwinTiming.idleMicroBurstFrames)
            return (cycles * GooseTwinTiming.idleMicroBurstFrames + micro) & 0x7FFF
        }
        let fps = Double(anim.defaultFps)
        return fps > 0 ? Int(elapsed * fps) & 0x7FFF : 0
    }

    static func idleLifeTick(elapsed: TimeInterval) -> Int {
        elapsed > 0 ? Int(elapsed / GooseTwinTiming.idleLifeTick) & 0x7FFF : 0
    }

    /// `honkFramesState` after a tap: 6 at the tap, one fewer every 125 ms.
    static func honkFramesLeft(sinceHonk: TimeInterval?) -> Int {
        guard let t = sinceHonk, t >= 0 else { return 0 }
        return max(GooseTwinTiming.honkBurstFrames - Int(t / GooseTwinTiming.honkFramePeriod), 0)
    }
}

/// What `blitTwinMonolithQuads` decides before it draws: which loop and frame, and the character's integer offset.
struct GooseTwinPose: Equatable, Sendable {
    let anim: TwinBaseAnim
    let frame: Int
    let charX: Int
    let charY: Int
    let comboFlap: Bool
    let petActive: Bool
    let blink: Bool
    var socketWord: Int64 { GooseTwinAtlasLut.socketWord(anim, frame) }

    static func resolve(base: TwinBaseAnim, tick: Int, idleLifeTick: Int, honkFramesLeft: Int, featherProgress: Float,
                        petProgress: Float, crouching: Bool, gazeX: Int = 0, gazeY: Int = 0, reduceMotion: Bool) -> GooseTwinPose {
        let comboFlap = !reduceMotion && featherProgress >= 0 && featherProgress <= 0.99
        let anim: TwinBaseAnim = comboFlap ? .chalkClap : honkFramesLeft > 0 ? .honkJump : base == .honkJump ? .idlePerch : base
        let frame: Int
        if comboFlap {
            frame = Int(kotlinRound(featherProgress * 6)) & 1
        } else if honkFramesLeft > 0 {
            frame = (GooseTwinTiming.honkBurstFrames - honkFramesLeft) & 3
        } else if tick == 0 && !reduceMotion && anim == .idlePerch && idleLifeTick % 7 == 4 {
            frame = 3
        } else {
            frame = tick % anim.frameCount
        }
        let honkJumpY = honkFramesLeft > 0 && !comboFlap ? -4 : 0
        let idleBobY = !reduceMotion && honkFramesLeft == 0 && !comboFlap && !crouching && anim == .idlePerch ? -(idleLifeTick & 1) : 0
        let petActive = petProgress >= 0 && petProgress <= 0.99
        let petBounceY = !reduceMotion && petActive && petProgress < 0.48 ? -1 : 0
        let crouchY = crouching && !reduceMotion ? 2 : 0
        let blink = !reduceMotion && honkFramesLeft == 0 && !comboFlap && idleLifeTick % 5 == 3
        return GooseTwinPose(anim: anim, frame: frame, charX: min(max(gazeX, -2), 2),
                             charY: min(max(gazeY, -1), 1) + honkJumpY + idleBobY + petBounceY + crouchY,
                             comboFlap: comboFlap, petActive: petActive, blink: blink)
    }
}
