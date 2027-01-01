import GooseAppState
import GooseBiohack
import Observation
import SwiftUI

/// A short spoken line under the goose (`HONK_WHISPER_TEXT` or the combo's deadpan metric). Text only, never a pill.
struct GooseTwinWhisper: Equatable, Sendable {
    let text: String
    let isCombo: Bool
    let serial: Int
    var duration: TimeInterval { isCombo ? GooseTwinTiming.comboWhisper : GooseTwinTiming.honkWhisper }
}

/// What the Today dial's Silly Goose is doing. The host updates the plan fields from the twin state machine; the
/// gesture layer records pokes, combos, pets and the crouch here, and only the sprite canvas reads the clocks.
@Observable
@MainActor
final class GooseTwinDialModel {
    var anim: TwinBaseAnim
    /// The chromatic rim's signal role (recovery band, strain, sleep, lab...).
    var rimRole: TwinSignalRole
    /// Spoken state, e.g. "idle perch".
    var stateLabel: String
    /// `plan.backdrop`: which of the five scenes stands behind the goose on the dial.
    private(set) var backdrop: TwinBackdropId = .dayCove
    /// `plan.state`, `plan.sockets` and `plan.eyeOverlay`: what the goose wears and which state props it shows.
    var twinState: TwinStateId = .idlePerch { didSet { refreshProps() } }
    var sockets: [SocketSlot: TwinPropId] = [:] { didSet { refreshProps() } }
    var eyeOverlay: TwinPropId? { didSet { refreshProps() } }
    /// `plan.piezoCueOnTransition`: overrides the honk patch, as `resolveHonkPiezoCue` does.
    var transitionCue: PiezoCueId?
    /// `resolveTwinFocusGaze` (x in -2...2, y in -1...1 logical texels).
    var gazeX = 0
    var gazeY = 0
    /// The host's `compileDeadpanComboWhisper` line for the next combo; `nil` compiles nothing and keeps the honk line.
    var comboWhisperText: String?

    private(set) var pokeCount = 0
    /// The poke squash the sprite draws at (`GooseMotionTokens.pressScale` at the bottom of a poke).
    var squash = 1.0
    private(set) var honkStartedAt: Date?
    private(set) var bursts = GooseTwinBursts()
    private(set) var crouching = false
    private(set) var whisper: GooseTwinWhisper?
    /// Props drawn after the character, derived once per plan change so a frame never builds an array.
    private(set) var propsAboveCharacter: [TwinProp] = []
    @ObservationIgnored private var combo = GooseTwinComboTracker()
    @ObservationIgnored private var whisperSerial = 0

    init(anim: TwinBaseAnim = .idlePerch, rimRole: TwinSignalRole = .recoveryHigh, stateLabel: String = "idle perch") {
        self.anim = anim
        self.rimRole = rimRole
        self.stateLabel = stateLabel
    }

    /// Takes a whole `TwinRenderPlan` (`applyLiveVisualToPlan` output) in one go.
    func apply(_ plan: TwinRenderPlan) {
        anim = GooseTwinAtlasMapping.anim(plan.loop)
        backdrop = plan.backdrop
        twinState = plan.state
        sockets = plan.sockets
        eyeOverlay = plan.eyeOverlay
        transitionCue = plan.piezoCueOnTransition
        stateLabel = plan.state.rawValue.lowercased().replacingOccurrences(of: "_", with: " ")
    }

    private func refreshProps() {
        propsAboveCharacter = GooseTwinAtlasMapping.propsAboveCharacter(state: twinState, sockets: sockets, eyeOverlay: eyeOverlay)
    }

    enum PokeOutcome: Equatable { case honk, combo }

    /// `onSingleTap`: the third rapid tap is a combo (feathers + combo whisper), every other tap a honk (jump, sonar
    /// ring, note, honk whisper). Reduce Motion keeps the whisper and drops the burst motion.
    ///
    /// A combo whispers only a non-blank `comboWhisperText` (Kotlin `isNullOrBlank`); otherwise it says nothing rather
    /// than the honk line. `refireHonkOnCombo` is Kotlin's `onComboTap == null` branch: the combo also replays the honk
    /// path (sonar, jump frames, honk whisper) because the host's honk handler is what runs.
    @discardableResult
    func poke(at now: Date = Date(), reduceMotion: Bool = false, refireHonkOnCombo: Bool = false) -> PokeOutcome {
        pokeCount += 1
        let isCombo = combo.record(nowMs: Int64((now.timeIntervalSinceReferenceDate * 1000).rounded(.down)))
        if isCombo {
            if !reduceMotion { bursts.trigger(.feather, at: now) }
            let comboText = comboWhisperText.flatMap { $0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : $0 }
            if refireHonkOnCombo {
                honk(at: now, reduceMotion: reduceMotion, whisper: comboText == nil)
            } else {
                honkStartedAt = nil
            }
            if let comboText {
                say(comboText, isCombo: true)
            } else if !refireHonkOnCombo {
                whisper = nil
            }
            return .combo
        }
        honk(at: now, reduceMotion: reduceMotion, whisper: true)
        return .honk
    }

    private func honk(at now: Date, reduceMotion: Bool, whisper: Bool) {
        if !reduceMotion && twinState != .offWrist { honkStartedAt = now }
        if !reduceMotion { bursts.trigger(.sonar, at: now) }
        if whisper { say(GooseTwinTiming.honkWhisperText, isCombo: false) }
    }

    func petRub(at now: Date = Date(), reduceMotion: Bool = false) {
        if !reduceMotion { bursts.trigger(.pet, at: now) }
    }

    func setCrouching(_ on: Bool) { crouching = on }

    func openPortal(at now: Date = Date(), reduceMotion: Bool = false) {
        crouching = false
        if !reduceMotion { bursts.trigger(.portal, at: now) }
    }

    /// Drops finished bursts and the finished honk so the canvas clock can pause again.
    func expire(now: Date = Date()) {
        for burst in GooseTwinBurst.allCases where bursts.progress(burst, at: now) < 0 { bursts.clear(burst) }
        if GooseTwinClock.honkFramesLeft(sinceHonk: honkStartedAt.map { now.timeIntervalSince($0) }) == 0 { honkStartedAt = nil }
    }

    /// When the motion of the last poke, pet or leap ends; `nil` when nothing runs.
    var motionDeadline: Date? {
        let honkEnd = honkStartedAt?.addingTimeInterval(Double(GooseTwinTiming.honkBurstFrames) * GooseTwinTiming.honkFramePeriod)
        return [bursts.deadline, honkEnd].compactMap { $0 }.max()
    }

    func clearWhisper(serial: Int) {
        if whisper?.serial == serial { whisper = nil }
    }

    private func say(_ text: String, isCombo: Bool) {
        whisperSerial += 1
        whisper = GooseTwinWhisper(text: text, isCombo: isCombo, serial: whisperSerial)
    }
}

/// Twin sprite frames and props pre-rasterised once into `CGImage`s (pixel-exact, `shouldInterpolate: false`): the
/// copper-role 40x40 frames, every prop in its signal role, and their 1-texel dilated silhouettes. Cut from the atlas
/// (`GooseRaster.loadBundledAtlas`) on first use, the way Kotlin pre-tints each role atlas once.
@MainActor
final class GooseTwinSpriteCache {
    let atlas: ArgbPixels
    let roles: GooseColorRoles
    let mono: Bool
    private var frames: [Int: CGImage] = [:]
    private var rims: [Int: CGImage] = [:]
    private var props: [Int: CGImage] = [:]
    private var propRims: [Int: CGImage] = [:]
    private var ambient: [Int: CGImage] = [:]
    private var cropped: [Int: CGImage] = [:]
    private var scenes: [Int: CGImage] = [:]

    init(atlas: ArgbPixels, roles: GooseColorRoles, mono: Bool = false) {
        self.atlas = atlas
        self.roles = roles
        self.mono = mono
    }

    /// `buildTwinSpriteFilter(tokens, role, mono)`: instrument / primary / the role's signal (primary in mono).
    func tint(_ role: TwinSignalRole) -> (r: RGBA8, g: RGBA8, b: RGBA8) {
        (roles.surfaceInstrument, roles.contentPrimary, mono ? roles.contentPrimary : Self.signal(role, roles))
    }

    /// `resolveTwinSignalColor` without the mono collapse.
    static func signal(_ role: TwinSignalRole, _ roles: GooseColorRoles) -> RGBA8 {
        switch role {
        case .copperWarning: roles.signalWarning
        case .recoveryHigh: roles.signalRecoveryHigh
        case .recoveryMid: roles.signalRecoveryMid
        case .recoveryLow: roles.signalRecoveryLow
        case .strain: roles.signalStrain
        case .sleep: roles.signalSleep
        case .labActive: roles.signalLabActive
        }
    }

    private func key(_ anim: TwinBaseAnim, _ frame: Int) -> Int { anim.loopIndex * 16 + GooseTwinAtlasLut.normalizeFrame(frame, anim.frameCount) }

    private func propKey(_ prop: TwinProp, _ frame: Int) -> Int {
        (TwinProp.allCases.firstIndex(of: prop) ?? 0) * 4 + GooseTwinAtlasLut.normalizeFrame(frame, GooseTwinAtlasLut.propFrameCount(prop))
    }

    private func cell(_ anim: TwinBaseAnim, _ frame: Int) -> ArgbPixels? {
        let side = GooseTwinAtlasLut.charCellPx
        return atlas.crop(x: GooseTwinAtlasLut.animSrcX(anim, frame), y: GooseTwinAtlasLut.animSrcY(anim, frame), width: side, height: side)
    }

    private func propCell(_ prop: TwinProp, _ frame: Int) -> ArgbPixels? {
        let side = GooseTwinAtlasLut.propSizePx(prop)
        return atlas.crop(x: GooseTwinAtlasLut.propSrcX(prop, frame), y: GooseTwinAtlasLut.propSrcY(prop), width: side, height: side)
    }

    private func cached(_ store: inout [Int: CGImage], _ k: Int, _ build: () -> ArgbPixels?) -> CGImage? {
        if let hit = store[k] { return hit }
        guard let image = build().flatMap(GooseRaster.makeImage) else { return nil }
        store[k] = image
        return image
    }

    private func tinted(_ src: ArgbPixels?, _ role: TwinSignalRole) -> ArgbPixels? {
        let t = tint(role)
        return src.map { GooseRaster.preTint($0, r: t.r, g: t.g, b: t.b) }
    }

    /// Crisp white standing goose basis: dark outline/eye (`surfaceInstrument`), white body and accent (`contentPrimary`).
    private func tintedWhite(_ src: ArgbPixels?) -> ArgbPixels? {
        src.map { GooseRaster.preTint($0, r: roles.surfaceInstrument, g: roles.contentPrimary, b: roles.contentPrimary) }
    }

    func frame(_ anim: TwinBaseAnim, _ frame: Int) -> CGImage? {
        cached(&frames, key(anim, frame)) { tintedWhite(cell(anim, frame)) }
    }

    /// The top `rows` of a frame (`spriteSrcHeight(isSwimming)`: a swimming goose's feet stay under water).
    func frame(_ anim: TwinBaseAnim, _ frame: Int, rows: Int) -> CGImage? {
        guard rows < GooseTwinAtlasLut.charCellPx else { return self.frame(anim, frame) }
        let k = key(anim, frame) << 6 | max(rows, 1)
        if let hit = cropped[k] { return hit }
        guard let image = self.frame(anim, frame)?.cropping(to: CGRect(x: 0, y: 0, width: GooseTwinAtlasLut.charCellPx, height: max(rows, 1)))
        else { return nil }
        cropped[k] = image
        return image
    }

    /// One of the five scenes of the Pond, from the first row of the atlas. The skill gives its three colours: water and reeds,
    /// then moon, sun and stars, then the light on the water. In mono they are the goose's own greys.
    func scene(_ backdrop: TwinBackdrop) -> CGImage? {
        cached(&scenes, backdrop.index) {
            let side = GooseTwinAtlasLut.backdropCellPx
            return atlas.crop(x: GooseTwinAtlasLut.backdropSrcX(backdrop), y: GooseTwinAtlasLut.backdropSrcY(backdrop), width: side, height: side)
                .map {
                    GooseRaster.preTint($0, r: mono ? roles.contentTertiary : RGBA8(0x265C56FF),
                                        g: mono ? roles.contentPrimary : RGBA8(0xD6DEE8FF),
                                        b: mono ? roles.contentPrimary : RGBA8(0xFFA659FF))
                }
        }
    }

    /// `getOrBuildDilatedRimMask`: opaque white, tinted at draw time with `.sourceAtop`.
    func rim(_ anim: TwinBaseAnim, _ frame: Int) -> CGImage? {
        cached(&rims, key(anim, frame)) { cell(anim, frame).map { GooseRaster.dilateAlphaMask4Neighbor($0) } }
    }

    /// A prop frame in its tint role (`blitSocketPropInteger`).
    func prop(_ prop: TwinProp, _ frame: Int) -> CGImage? {
        cached(&props, propKey(prop, frame)) { tinted(propCell(prop, frame), GooseTwinAtlasMapping.tintRole(prop)) }
    }

    func propRim(_ prop: TwinProp, _ frame: Int) -> CGImage? {
        cached(&propRims, propKey(prop, frame)) { propCell(prop, frame).map { GooseRaster.dilateAlphaMask4Neighbor($0) } }
    }

    /// An ambient 24x24 FX frame pre-tinted with a ripple filter (`buildBioluminescentRippleFilter`) for the pond.
    func ambientFx(_ fx: TwinAmbientFx, _ frame: Int, ripple: (r: RGBA8, g: RGBA8, b: RGBA8)) -> CGImage? {
        cached(&ambient, (TwinAmbientFx.allCases.firstIndex(of: fx) ?? 0) * 2 + GooseTwinAtlasLut.normalizeFrame(frame, fx.frameCount)) {
            atlas.crop(x: GooseTwinAtlasLut.ambientFxSrcX(fx, frame), y: fx.atlasY, width: fx.sizePx, height: fx.sizePx)
                .map { GooseRaster.preTint($0, r: ripple.r, g: ripple.g, b: ripple.b) }
        }
    }
}

/// Borderless Optical Obsidian aperture holding the Silly Goose (`GooseTwinDialAperture`): an integer-scaled pixel
/// sprite with its socketed props, a 1-texel chromatic rim, state motes, honk / combo / pet / portal bursts, a
/// whispered line, a tactile poke, a pet rub, and a crouch-then-leap long press into the Pocket Pond.
struct GooseTwinDialApertureView: View {
    /// `TWIN_PORTHOLE_DIAMETER_DP`, `STAGE_LOGICAL_PX`, `MONOLITH_LOGICAL_SPAN_PX` (GooseTwinDialAperture.kt:117-137).
    nonisolated static let portholeDiameter = 168.0
    nonisolated static let stageSide = 120.0
    nonisolated static let monolithSpan = 73

    let model: GooseTwinDialModel
    let sprites: GooseTwinSpriteCache
    var onOpenPond: (() -> Void)?
    /// A single honk tap (Kotlin `onHonkTap`) and the third rapid tap (`onComboTap`).
    var onHonk: (() -> Void)?
    var onCombo: (() -> Void)?
    var onPetRub: (() -> Void)?
    /// The piezo patch each gesture asks for. `Design/` stays pure UI: the host plays it (R6-04b).
    var onPiezoCue: ((GoosePiezoPatch) -> Void)?
    /// Draws the whisper at the porthole's foot. A host that places the whisper itself (Today, under the dial) passes
    /// `false`: the twin still times and clears the whisper, it only leaves the words to the host.
    var showsWhisperLine = true

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// Given on the dial only. Elsewhere no Pond stands behind the goose.
    @Environment(\.gooseDialMiddle) private var dialMiddle

    var body: some View {
        ZStack {
            GooseTwinSpriteCanvas(model: model, sprites: sprites)
                .background {
                    if let dialMiddle { GooseTwinPondScene(model: model, sprites: sprites).offset(y: dialMiddle) }
                }
            GooseTwinPokeTarget(model: model, actions: actions)
                .frame(width: Self.stageSide, height: Self.stageSide)
            GooseTwinWhisperLine(model: model, showsText: showsWhisperLine)
        }
        .frame(width: Self.portholeDiameter, height: Self.portholeDiameter)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Silly Goose biometric twin, \(model.stateLabel). Honk trigger.")
        .accessibilityAddTraits(.isButton)
        .accessibilityAction { actions.tap() }
        .accessibilityActions {
            if onOpenPond != nil {
                Button("Open Pocket Pond world") { actions.leap() }
            }
        }
    }

    private var actions: GooseTwinActions {
        GooseTwinActions(model: model, reduceMotion: reduceMotion, onOpenPond: onOpenPond, onHonk: onHonk, onCombo: onCombo,
                         onPetRub: onPetRub, onPiezoCue: onPiezoCue)
    }
}

/// The Pond at the hour of the dial, behind the goose. It stands round the middle of the dial and not of the goose: `GooseDial` in
/// `charts.md` has the numbers. It never moves, so the goose's clock does not draw it again.
private struct GooseTwinPondScene: View {
    /// Twice its size in the atlas.
    private static let side: CGFloat = 192
    /// Its middle is this far above the middle of the dial.
    private static let above: CGFloat = 36
    private static let radius: CGFloat = 105

    let model: GooseTwinDialModel
    let sprites: GooseTwinSpriteCache

    var body: some View {
        if let image = sprites.scene(Self.scene(model.backdrop)) {
            Image(decorative: image, scale: 1)
                .resizable()
                .interpolation(.none)
                .frame(width: Self.side, height: Self.side)
                .offset(y: -Self.above)
                .frame(width: 2 * Self.radius, height: 2 * Self.radius)
                // Whole down to 41% of the circle and gone at 51%, so nothing stands behind the figure.
                .mask {
                    LinearGradient(stops: [.init(color: .black, location: 0.41), .init(color: .clear, location: 0.51)],
                                   startPoint: .top, endPoint: .bottom)
                }
                .mask {
                    LinearGradient(stops: [.init(color: .clear, location: 0.06), .init(color: .black, location: 0.2),
                                           .init(color: .black, location: 0.8), .init(color: .clear, location: 0.94)],
                                   startPoint: .leading, endPoint: .trailing)
                }
                .clipShape(Circle())
                .allowsHitTesting(false)
        }
    }

    /// `toAtlasBackdrop`.
    private static func scene(_ backdrop: TwinBackdropId) -> TwinBackdrop {
        switch backdrop {
        case .dawnCove: .dawnCove
        case .dayCove: .dayCove
        case .duskCove: .duskCove
        case .nightCampfireCove: .nightCampfire
        case .openWaterRegatta: .sailingRegatta
        }
    }
}

/// The dial's callbacks, bound to the model: what each recognised gesture does.
@MainActor
struct GooseTwinActions {
    let model: GooseTwinDialModel
    let reduceMotion: Bool
    let onOpenPond: (() -> Void)?
    let onHonk: (() -> Void)?
    let onCombo: (() -> Void)?
    let onPetRub: (() -> Void)?
    let onPiezoCue: ((GoosePiezoPatch) -> Void)?

    var hasPondDoor: Bool { onOpenPond != nil }

    /// The host's honk handler runs first: it steps the twin machine and `apply`s the post-tap plan, so the honk cue
    /// resolves against that plan, as Kotlin resolves it from `tappedStep.plan` (D47-1).
    func tap() {
        switch model.poke(reduceMotion: reduceMotion, refireHonkOnCombo: onCombo == nil) {
        case .combo:
            if let onCombo {
                onCombo()
                onPiezoCue?(GooseTwinPiezoCue.combo)
            } else {
                honk()
            }
        case .honk:
            honk()
        }
        squash()
    }

    private func honk() {
        onHonk?()
        onPiezoCue?(GooseTwinPiezoCue.honk(state: model.twinState, transitionCue: model.transitionCue))
    }

    func pet() {
        model.petRub(reduceMotion: reduceMotion)
        onPiezoCue?(GooseTwinPiezoCue.petRub)
        onPetRub?()
    }

    func crouch(_ on: Bool) { model.setCrouching(on) }

    func leap() {
        guard let onOpenPond else { return }
        model.openPortal(reduceMotion: reduceMotion)
        onPiezoCue?(GooseTwinPiezoCue.pondLeap)
        onOpenPond()
    }

    private func squash() {
        guard !reduceMotion else { return }
        withAnimation(GooseMotion.animation(GooseMotionTokens.press)) {
            model.squash = GooseMotionTokens.pressScale
        } completion: {
            withAnimation(GooseMotion.animation(GooseMotionTokens.settle)) { model.squash = 1 }
        }
    }
}

/// The animated sprite. Its clock only runs while the scene is active, its door is lit, the dial is on screen, motion is
/// allowed and something moves (the loop, or a burst that is still playing). Paused, it still draws the goose, holding
/// its frame. Under Low Power Mode it holds its loop's still pose and wakes only on the 1.6 s life tick.
private struct GooseTwinSpriteCanvas: View {
    let model: GooseTwinDialModel
    let sprites: GooseTwinSpriteCache

    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.gooseDoorIsActive) private var doorIsActive
    @Environment(\.gooseLowPowerMode) private var lowPowerMode
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.displayScale) private var displayScale
    @Environment(\.gooseTheme) private var theme
    @State private var epoch = Date()
    /// Some of the dial lies inside its scroll view's visible bounds (always true outside a scroll view).
    @State private var onScreen = true

    var body: some View {
        let base = model.anim
        let deadline = model.motionDeadline
        let bursting = deadline != nil
        let fps = Double(base.defaultFps)
        // `shouldRunTwinTicker`: no ticks off-screen, under Reduce Motion, or for a static loop with no burst playing.
        let isPaused = scenePhase != .active || reduceMotion || (fps <= 0 && !bursting) || !doorIsActive || !onScreen
        let schedule = GooseTwinFrameSchedule(epoch: epoch, cadence: isPaused ? .paused : bursting ? .burst : lowPowerMode ? .rest : .loop(base))
        let scene = GooseTwinStageScene(state: GooseTwinStageState(model), sprites: sprites, theme: theme, rimColor: rimColor,
                                        reduceMotion: reduceMotion, holdsLoop: lowPowerMode)
        TimelineView(schedule) { context in
            let now = isPaused ? epoch : context.date
            Canvas { gc, size in
                scene.draw(gc, size: size, scale: displayScale, now: now, epoch: epoch)
            }
        }
        .onGeometryChange(for: Bool.self, of: { GooseTwinFrameSchedule.isOnScreen(viewport: $0.bounds(of: .scrollView), size: $0.size) }) {
            onScreen = $0
        }
        .scaleEffect(model.squash)
        .allowsHitTesting(false)
        .task(id: deadline) {
            guard let deadline else { return }
            try? await Task.sleep(for: .seconds(max(deadline.timeIntervalSinceNow, 0) + 0.02))
            model.expire()
        }
    }

    /// `targetRimColor`: content primary in mono, else the signal role.
    private var rimColor: RGBA8 {
        sprites.mono ? theme.roles.contentPrimary : theme.roles[role(model.rimRole)]
    }

    /// `resolveTwinSignalColor`.
    private func role(_ signal: TwinSignalRole) -> GooseColorRole {
        switch signal {
        case .copperWarning: return .signalWarning
        case .recoveryHigh: return .signalRecoveryHigh
        case .recoveryMid: return .signalRecoveryMid
        case .recoveryLow: return .signalRecoveryLow
        case .strain: return .signalStrain
        case .sleep: return .signalSleep
        case .labActive: return .signalLabActive
        }
    }
}

/// The dial's redraw times: exactly the instants a frame can change, never a fixed rate (`runApertureShutterLoop` +
/// `runIdleLifePulseLoop`). Through the 14 s idle-perch latch it wakes only for the 1.6 s life tick (blink, bob,
/// motes), then for each 240 ms micro frame after the latch; other loops wake per loop frame and life tick; a
/// burst (honk, combo, pet, portal) runs at the burst rate until it expires; resting (Low Power Mode), it wakes only
/// for the life tick, the slowest cadence it has; paused, it yields its start and stops.
struct GooseTwinFrameSchedule: TimelineSchedule, Equatable {
    enum Cadence: Equatable {
        case paused
        case burst
        case loop(TwinBaseAnim)
        /// The loop held on its still pose, redrawn only on the 1.6 s life tick (Low Power Mode).
        case rest
    }

    /// Bursts are continuous progress curves (sonar ring, feathers), so they redraw at 60 Hz while they last.
    static let burstInterval = 1.0 / 60
    /// Entries land this far past each boundary, so the frame computed at the entry's date is the new one.
    static let boundaryLead = 0.001

    let epoch: Date
    let cadence: Cadence

    func entries(from startDate: Date, mode: TimelineScheduleMode) -> Entries { Entries(schedule: self, upcoming: startDate) }

    struct Entries: Sequence, IteratorProtocol {
        let schedule: GooseTwinFrameSchedule
        var upcoming: Date?

        mutating func next() -> Date? {
            guard let current = upcoming else { return nil }
            upcoming = schedule.change(after: current)
            return current
        }
    }

    /// The first instant after `date` at which the drawn frame changes; nil when nothing will.
    func change(after date: Date) -> Date? {
        switch cadence {
        case .paused:
            return nil
        case .burst:
            return date.addingTimeInterval(Self.burstInterval)
        case .rest:
            let t = max(date.timeIntervalSince(epoch) - Self.boundaryLead + 1e-4, 0)
            return epoch.addingTimeInterval(Self.nextMultiple(after: t, of: GooseTwinTiming.idleLifeTick) + Self.boundaryLead)
        case .loop(let anim):
            // Measured from just past the previous entry (Date carries ~0.1 µs of noise at today's epochs).
            let t = max(date.timeIntervalSince(epoch) - Self.boundaryLead + 1e-4, 0)
            var next = Self.nextMultiple(after: t, of: GooseTwinTiming.idleLifeTick)
            if anim == .idlePerch {
                next = min(next, Self.nextIdlePerchFrame(after: t))
            } else if anim.defaultFps > 0 {
                next = min(next, Self.nextMultiple(after: t, of: 1 / Double(anim.defaultFps)))
            }
            return epoch.addingTimeInterval(next + Self.boundaryLead)
        }
    }

    private static func nextMultiple(after t: Double, of period: Double) -> Double {
        ((t / period).rounded(.down) + 1) * period
    }

    /// Whether a view of `size` shows any part of itself inside its scroll view's visible bounds, `viewport`, given in
    /// the view's own coordinates (`GeometryProxy.bounds(of: .scrollView)`). Outside a scroll view (`nil`) it is on
    /// screen.
    static func isOnScreen(viewport: CGRect?, size: CGSize) -> Bool {
        guard let viewport else { return true }
        return viewport.intersects(CGRect(origin: .zero, size: size))
    }

    /// The micro-frame changes of each `idlePerchLatch + 5 x 240 ms` cycle (`GooseTwinClock.tick`). The first micro
    /// frame repeats the latched one, so the first change lands 240 ms after the latch ends; the fifth boundary is the
    /// next cycle's start, where the tick moves on again.
    private static func nextIdlePerchFrame(after t: Double) -> Double {
        let micro = GooseTwinTiming.idleMicroBurstPeriod, frames = GooseTwinTiming.idleMicroBurstFrames
        let cycle = GooseTwinTiming.idlePerchLatch + Double(frames) * micro
        let start = (t / cycle).rounded(.down) * cycle
        for k in 1...frames {
            let boundary = start + GooseTwinTiming.idlePerchLatch + Double(k) * micro
            if boundary > t { return boundary }
        }
        return start + cycle + GooseTwinTiming.idlePerchLatch + micro
    }
}

/// Everything a dial frame reads from the model, captured in `body` so SwiftUI tracks each field: a plan or gesture
/// change redraws even while the clock is paused.
private struct GooseTwinStageState: Equatable {
    let anim: TwinBaseAnim
    let twinState: TwinStateId
    let sockets: [SocketSlot: TwinPropId]
    let eyeOverlay: TwinPropId?
    let propsAbove: [TwinProp]
    let gazeX: Int
    let gazeY: Int
    let crouching: Bool
    let honkStartedAt: Date?
    let bursts: GooseTwinBursts

    @MainActor
    init(_ model: GooseTwinDialModel) {
        anim = model.anim
        twinState = model.twinState
        sockets = model.sockets
        eyeOverlay = model.eyeOverlay
        propsAbove = model.propsAboveCharacter
        gazeX = model.gazeX
        gazeY = model.gazeY
        crouching = model.crouching
        honkStartedAt = model.honkStartedAt
        bursts = model.bursts
    }
}

/// One frame of `blitTwinMonolithQuads`, on whole device pixels.
@MainActor
private struct GooseTwinStageScene {
    let state: GooseTwinStageState
    let sprites: GooseTwinSpriteCache
    let theme: GooseSwiftUITheme
    let rimColor: RGBA8
    let reduceMotion: Bool
    /// Low Power Mode: the loop stays on its still pose (tick 0); the life tick, taps and bursts still draw.
    var holdsLoop = false

    func draw(_ gc: GraphicsContext, size: CGSize, scale: Double, now: Date, epoch: Date) {
        let dstSide = max(Int((min(size.width, size.height) * scale).rounded()), Int(GooseTwinDialApertureView.stageSide))
        let texel = max(dstSide / GooseTwinDialApertureView.monolithSpan, 1)
        let cell = GooseTwinAtlasLut.charCellPx
        let origin = (x: (Int((size.width * scale).rounded()) - cell * texel) / 2, y: (Int((size.height * scale).rounded()) - cell * texel) / 2)
        let px = GooseTwinTexels(gc: gc, scale: scale, originX: origin.x, originY: origin.y, texel: texel)
        let rim = Color(goose: rimColor)

        let elapsed = now.timeIntervalSince(epoch)
        let motion = !reduceMotion
        let bursts = state.bursts
        let progress = (sonar: bursts.progress(.sonar, at: now), feather: bursts.progress(.feather, at: now),
                        pet: bursts.progress(.pet, at: now), portal: bursts.progress(.portal, at: now))
        let particles = GooseTwinParticles(px: px, dstSide: dstSide, scale: scale, rim: rim, roles: theme.roles, mono: sprites.mono,
                                           reduceMotion: reduceMotion)

        if state.twinState == .offWrist {
            let sign = TwinBaseAnim.offWristSignpost
            particles.draw(socketWord: GooseTwinAtlasLut.socketWord(sign, 0), charX: 0, charY: 0, sonar: progress.sonar,
                           feather: progress.feather, pet: progress.pet, portal: progress.portal)
            px.rimLayer(rim) { layer in px.blit(layer, sprites.rim(sign, 0), x: -1, y: -1, side: cell + 2) }
            px.blit(gc, sprites.frame(sign, 0), x: 0, y: 0, side: cell)
            return
        }

        let honkLeft = motion ? GooseTwinClock.honkFramesLeft(sinceHonk: state.honkStartedAt.map { now.timeIntervalSince($0) }) : 0
        let lifeTick = motion ? GooseTwinClock.idleLifeTick(elapsed: elapsed) : 0
        let tick = motion && !holdsLoop ? GooseTwinClock.tick(state.anim, elapsed: elapsed) : 0
        let pose = GooseTwinPose.resolve(base: state.anim, tick: tick,
                                         idleLifeTick: lifeTick, honkFramesLeft: honkLeft, featherProgress: progress.feather,
                                         petProgress: progress.pet, crouching: state.crouching, gazeX: state.gazeX,
                                         gazeY: state.gazeY, reduceMotion: reduceMotion)
        let word = pose.socketWord

        GooseTwinMotes(px: px, rim: rim, roles: theme.roles, mono: sprites.mono)
            .draw(state: state.twinState, eyeOverlay: state.eyeOverlay, tick: tick, idleLifeTick: lifeTick, reduceMotion: reduceMotion,
                  charX: pose.charX, charY: pose.charY)
        particles.draw(socketWord: word, charX: pose.charX, charY: pose.charY, sonar: progress.sonar, feather: progress.feather,
                       pet: progress.pet, portal: progress.portal)

        // Pass 1: the 1-texel rim around the character and its socketed gear, tinted once with `.sourceAtop`.
        let mount = state.sockets[.mount].map(GooseTwinAtlasMapping.prop)
        px.rimLayer(rim) { layer in
            if let mount { blitPropRim(px, layer, mount, word, pose, tick) }
            px.blit(layer, sprites.rim(pose.anim, pose.frame), x: pose.charX - 1, y: pose.charY - 1, side: cell + 2)
            for slot in GooseTwinAtlasMapping.rimSlotsAboveCharacter {
                if let id = state.sockets[slot] { blitPropRim(px, layer, GooseTwinAtlasMapping.prop(id), word, pose, tick) }
            }
        }
        // Pass 2: integer-scaled sprite and props.
        if let mount { blitProp(px, gc, mount, word, pose, tick) }
        px.blit(gc, sprites.frame(pose.anim, pose.frame), x: pose.charX, y: pose.charY, side: cell)
        drawEye(px, pose, word)
        for prop in state.propsAbove { blitProp(px, gc, prop, word, pose, tick) }
    }

    private func blitProp(_ px: GooseTwinTexels, _ gc: GraphicsContext, _ prop: TwinProp, _ word: Int64, _ pose: GooseTwinPose, _ tick: Int) {
        let frame = tick % GooseTwinAtlasLut.propFrameCount(prop)
        let at = GooseTwinAtlasMapping.propOffset(prop, socketWord: word, charX: pose.charX, charY: pose.charY)
        px.blit(gc, sprites.prop(prop, frame), x: at.x, y: at.y, side: GooseTwinAtlasLut.propSizePx(prop))
    }

    private func blitPropRim(_ px: GooseTwinTexels, _ layer: GraphicsContext, _ prop: TwinProp, _ word: Int64, _ pose: GooseTwinPose,
                             _ tick: Int) {
        let frame = tick % GooseTwinAtlasLut.propFrameCount(prop)
        let at = GooseTwinAtlasMapping.propOffset(prop, socketWord: word, charX: pose.charX, charY: pose.charY)
        px.blit(layer, sprites.propRim(prop, frame), x: at.x - 1, y: at.y - 1, side: GooseTwinAtlasLut.propSizePx(prop) + 2)
    }

    /// `drawEyeMicroLifeOverlay`: blink, the happy closed eye of a pet, or a gaze glint.
    private func drawEye(_ px: GooseTwinTexels, _ pose: GooseTwinPose, _ word: Int64) {
        guard state.eyeOverlay == nil, GooseTwinAtlasMapping.isAwakeEye(pose.anim) else { return }
        let eyeX = pose.charX + GooseTwinAtlasLut.socketX(word, .head)
        let eyeY = pose.charY + GooseTwinAtlasLut.socketY(word, .head) + 2
        let primary = Color(goose: theme.roles.contentPrimary), instrument = Color(goose: theme.roles.surfaceInstrument)
        if pose.petActive || pose.blink {
            px.texel(eyeX, eyeY, primary)
            px.texel(eyeX, eyeY + 1, instrument)
            if pose.petActive { px.texel(eyeX + 1, eyeY + 1, instrument) }
        } else if state.gazeX != 0 || state.gazeY != 0 {
            px.texel(eyeX, eyeY, primary)
            px.texel(eyeX + min(max(state.gazeX, -1), 1), eyeY + min(max(state.gazeY, -1), 1), instrument)
        }
    }
}

/// Logical-texel drawing on whole device pixels (`drawSnapTexel`, `blitIntegerQuad`).
private struct GooseTwinTexels {
    let gc: GraphicsContext
    let scale: Double
    let originX: Int
    let originY: Int
    let texel: Int

    func pt(_ devicePx: Int) -> Double { Double(devicePx) / scale }

    func rect(_ x: Int, _ y: Int, _ w: Int = 1, _ h: Int = 1) -> CGRect {
        CGRect(x: pt(originX + x * texel), y: pt(originY + y * texel), width: pt(w * texel), height: pt(h * texel))
    }

    func texel(_ x: Int, _ y: Int, _ color: Color, width: Int = 1, height: Int = 1) {
        gc.fill(Path(rect(x, y, width, height)), with: .color(color))
    }

    func blit(_ target: GraphicsContext, _ image: CGImage?, x: Int, y: Int, side: Int) {
        guard let image else { return }
        target.draw(Image(decorative: image, scale: 1).interpolation(.none), in: rect(x, y, side, side))
    }

    /// Draws white masks into one layer, then tints the whole layer with `.sourceAtop` (Kotlin `tint(rim, SrcIn)`).
    func rimLayer(_ rim: Color, _ masks: (GraphicsContext) -> Void) {
        gc.drawLayer { layer in
            masks(layer)
            layer.blendMode = .sourceAtop
            layer.fill(Path(CGRect(x: -1e4, y: -1e4, width: 2e4, height: 2e4)), with: .color(rim))
        }
    }
}

/// `drawGestureParticlesAndRings`: sonar ring + rising note (honk), portal ripple (pond leap), feather flap (combo)
/// and sparkles (pet). Each burst is a pure function of its progress, so the pool is the four burst clocks.
private struct GooseTwinParticles {
    let px: GooseTwinTexels
    let dstSide: Int
    let scale: Double
    let rim: Color
    let roles: GooseColorRoles
    let mono: Bool
    let reduceMotion: Bool

    func draw(socketWord word: Int64, charX: Int, charY: Int, sonar: Float, feather: Float, pet: Float, portal: Float) {
        let t = Double(px.texel)
        let feetX = Double(px.originX) + 20 * t, feetY = Double(px.originY) + 35 * t
        let side = Double(dstSide)
        // 0.5 dp ring, 2 dp edge pad, 8 dp minimum radius, in device pixels.
        let stroke = 0.5, edgePad = 2 * scale, minRing = 8 * scale
        let maxRadius = max(min(feetX, side - feetX, feetY, side - feetY) - edgePad, minRing)
        let minRadius = max(10 * t, minRing)

        if sonar >= 0 && sonar <= 1 {
            let p = Double(sonar)
            let radius = reduceMotion ? minRadius + (maxRadius - minRadius) * 0.55 : minRadius + (maxRadius - minRadius) * p
            let alpha = (1 - p) * 0.85
            if alpha > 0.01 { ring(feetX, feetY, radius, rim.opacity(alpha), stroke) }
            if !reduceMotion && sonar < 0.85 {
                let noteX = charX + GooseTwinAtlasLut.socketX(word, .beak) + 4 + kotlinRound(sonar * 3)
                let noteY = charY + GooseTwinAtlasLut.socketY(word, .beak) - 4 - kotlinRound(sonar * 10)
                let note = rim.opacity((1 - p) * 0.9)
                px.texel(noteX, noteY, note, width: 2)
                px.texel(noteX + 1, noteY - 2, note, height: 2)
                px.texel(noteX + 2, noteY - 2, note)
            }
        }
        if portal >= 0 && portal <= 1 {
            let p = Double(portal)
            let radius = minRadius + (maxRadius - minRadius) * (reduceMotion ? 0.65 : p)
            let alpha = (1 - p) * 0.9
            if alpha > 0.01 { ring(Double(px.originX) + 20 * t, Double(px.originY) + 20 * t, radius, rim.opacity(alpha), stroke) }
        }
        if feather >= 0 && feather <= 0.99 && !reduceMotion {
            let alpha = Double(min(max(1 - feather, 0), 1))
            let primary = Color(goose: roles.contentPrimary).opacity(alpha)
            let step = kotlinRound(feather * 11), drop = kotlinRound(feather * feather * 4)
            px.texel(charX + 12 - step, charY + 18 - step / 2 + drop, primary, width: 2)
            px.texel(charX + 26 + step, charY + 17 - step / 2 + drop, primary, width: 2)
            px.texel(charX + 9 - (step * 2) / 3, charY + 25 + drop, rim.opacity(alpha))
            px.texel(charX + 29 + (step * 2) / 3, charY + 24 + drop, rim.opacity(alpha))
        }
        if pet >= 0 && pet <= 0.99 {
            let alpha = Double(min(max(1 - pet, 0), 1))
            let warm = Color(goose: mono ? roles.contentPrimary : roles.signalWarning).opacity(alpha)
            let headX = GooseTwinAtlasLut.socketX(word, .head), headY = GooseTwinAtlasLut.socketY(word, .head)
            let lift = reduceMotion ? 0 : kotlinRound(pet * 5)
            px.texel(charX + headX - 5, charY + headY - 2 - lift, warm)
            px.texel(charX + headX + 6, charY + headY - 3 - lift, warm)
            px.texel(charX + headX + 1, charY + headY - 6 - lift, rim.opacity(alpha))
        }
    }

    private func ring(_ cx: Double, _ cy: Double, _ radius: Double, _ color: Color, _ strokePt: Double) {
        let r = radius / scale, c = CGPoint(x: cx / scale, y: cy / scale)
        px.gc.stroke(Path(ellipseIn: CGRect(x: c.x - r, y: c.y - r, width: r * 2, height: r * 2)), with: .color(color), lineWidth: strokePt)
    }
}

/// `drawStateAuraMotes`: a few snapped texels of state life around the goose (caffeine sparks, sleep stars, meal
/// crumbs, sprint streaks, lab shimmer, idle dust).
private struct GooseTwinMotes {
    let px: GooseTwinTexels
    let rim: Color
    let roles: GooseColorRoles
    let mono: Bool

    func draw(state: TwinStateId, eyeOverlay: TwinPropId?, tick: Int, idleLifeTick: Int, reduceMotion: Bool, charX: Int, charY: Int) {
        let phase = reduceMotion ? 0 : (tick + idleLifeTick) & 7
        let amber = Color(goose: mono ? roles.contentPrimary : roles.signalWarning)
        let dream = Color(goose: mono ? roles.contentPrimary : roles.stageLight)
        let lab = Color(goose: mono ? roles.contentPrimary : roles.signalLabActive)
        func dot(_ x: Int, _ y: Int, _ c: Color, _ a: Double, width: Int = 1) { px.texel(charX + x, charY + y, c.opacity(a), width: width) }
        switch state {
        case .batemanWiredEye:
            let lift = phase & 3
            dot(35, 18 - lift, rim, 0.72)
            dot(37, 15 - (lift & 1), amber, 0.75)
            dot(39, 12 - ((lift + 1) & 3), rim, 0.48)
            dot(31, 11 + (lift & 1), amber, 0.65)
        case .sleepLoaf:
            let a = reduceMotion || phase & 1 == 0 ? 0.58 : 0.30
            let b = reduceMotion || phase & 2 == 0 ? 0.42 : 0.66
            dot(-5, 6, rim, a)
            dot(37, 5, dream, b)
            dot(41, 13, rim, a * 0.8)
            dot(2, 2, dream, b * 0.7)
        case .postMealPeckGulp:
            let rise = phase & 3
            dot(36, 24 - rise, rim, 0.62)
            dot(40, 22 - (rise & 1), rim, 0.45)
            dot(34, 35, rim, 0.55)
            dot(42, 35, amber, 0.48)
        case .z4Z5Sprint:
            let slide = reduceMotion ? 0 : (phase & 3) * 2
            dot(-6 - (slide & 2), 16, rim, 0.72, width: 4)
            dot(-9 - ((slide + 1) & 3), 21, rim, 0.56, width: 5)
            dot(-5 - (slide & 1), 26, rim, 0.42, width: 3)
        default:
            // An idle goose gets no drifting motes: three faint texels around a perched bird read as dust (D55 B9).
            if eyeOverlay == .labGoggles {
                let shimmer = reduceMotion || phase & 1 == 0 ? 0.52 : 0.32
                dot(-4, 7, rim, shimmer)
                dot(36, 6, lab, shimmer)
                dot(39, 18, rim, shimmer * 0.85)
            }
        }
    }
}

/// The whispered line at the porthole's foot (`GooseType.Coordinate` for a honk, `Caption` over two lines for a
/// combo, `contentSecondary`). Fades in and out; snaps under Reduce Motion.
private struct GooseTwinWhisperLine: View {
    let model: GooseTwinDialModel
    /// False when the host draws the words: the line keeps its timer (the whisper still clears) and draws nothing.
    var showsText = true

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        let whisper = model.whisper
        VStack {
            Spacer(minLength: 0)
            if let whisper, showsText {
                Text(whisper.text)
                    .gooseType(whisper.isCombo ? .caption : .coordinate, color: .contentSecondary)
                    .multilineTextAlignment(.center)
                    .lineLimit(whisper.isCombo ? 2 : 1)
                    .frame(maxWidth: GooseTwinDialApertureView.portholeDiameter)
                    .padding(.horizontal, GooseSpacing.s4)
                    .padding(.bottom, GooseSpacing.s4)
                    .transition(.opacity)
                    .id(whisper.serial)
            }
        }
        .animation(GooseMotion.animation(GooseMotionTokens.attenuate, reduceMotion: reduceMotion), value: whisper?.serial)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
        .task(id: whisper?.serial) {
            guard let whisper else { return }
            try? await Task.sleep(for: .seconds(whisper.duration))
            model.clearWhisper(serial: whisper.serial)
        }
    }
}

/// The 96-pt sprite zone runs `GooseTwinPressTracker`: tap honks or combos, a horizontal stroke pets, and with a pond
/// door a 120 ms hold crouches and the long-press timeout leaps. Vertical strokes stay with the scroll view.
private struct GooseTwinPokeTarget: View {
    let model: GooseTwinDialModel
    let actions: GooseTwinActions

    @State private var tracker = GooseTwinPressTracker(hasLongPress: false)
    @State private var holdTask: Task<Void, Never>?
    @State private var downAt = CGPoint.zero

    /// Android `touchSlop` is 8 dp.
    private static let slop = GooseTwinPressTracker.dragSlop

    var body: some View {
        Color.clear
            .contentShape(Circle())
            .gooseScrub(onChanged: { location in
                if !tracker.isDown {
                    tracker = GooseTwinPressTracker(hasLongPress: actions.hasPondDoor)
                    tracker.down()
                    downAt = location
                    startHoldClock()
                }
                handle(tracker.moved(dx: location.x - downAt.x, dy: location.y - downAt.y, slop: Self.slop))
            }, onEnded: { cancelled in
                // Cancelled: the scroll took the touch, so finish without a tap.
                handle(cancelled ? tracker.cancel() : tracker.up())
            })
            .sensoryFeedback(trigger: model.pokeCount) { _, _ in GooseVibration.isOn ? .impact(weight: .light) : nil }
            .onDisappear { holdTask?.cancel() }
    }

    /// Kotlin's `withTimeoutOrNull` steps: one wake at the crouch onset, one at the long-press timeout.
    private func startHoldClock() {
        holdTask?.cancel()
        guard tracker.hasLongPress else { return }
        holdTask = Task { @MainActor in
            var slept: Int64 = 0
            for ms in [GooseTwinTiming.crouchOnsetMs, GooseTwinTiming.longPressTimeoutMs] {
                try? await Task.sleep(for: .milliseconds(ms - slept))
                if Task.isCancelled { return }
                slept = ms
                handle(tracker.held(elapsedMs: ms))
            }
        }
    }

    private func handle(_ events: [GooseTwinPressTracker.Event]) {
        for event in events {
            switch event {
            case .crouch(let on): actions.crouch(on)
            case .petRub: actions.pet()
            case .tap: actions.tap()
            case .longPress: actions.leap()
            }
        }
        if !tracker.isDown || events.contains(.longPress) { holdTask?.cancel() }
    }
}
