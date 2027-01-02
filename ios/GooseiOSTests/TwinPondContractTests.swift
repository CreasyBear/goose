import CoreGraphics
import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI
import Testing
@testable import GooseiOS

/// The Silly Goose dial's props, combos, whispers, bursts, crouch-then-leap and piezo hook, and
/// the Pocket Pond's landmarks, cameos, swim wakes and weather, against GooseTwinDialAperture.kt / GoosePondScene.kt.
@MainActor
struct TwinPondContractTests {
    private static func atlas(_ name: String) throws -> ArgbPixels {
        try #require(GooseRaster.loadAtlasPng(url: try RepoFiles.url("ios/GooseiOS/Resources/Twin/\(name).png")))
    }

    private func plan(_ state: TwinStateId, loop: CoreLoopId = .idlePerch, sockets: [SocketSlot: TwinPropId] = [:],
                      eye: TwinPropId? = nil) -> TwinRenderPlan {
        TwinRenderPlan(state: state, species: .starterGoose, loop: loop, backdrop: .dayCove, framePeriodMs: 250, sockets: sockets,
                       eyeOverlay: eye, signalAccent: .recoveryTier, detectedConfounderToFlag: nil, hasConfounderStack: false,
                       piezoCueOnTransition: nil)
    }

    // MARK: Combo and whispers

    @Test func comboFiresOnThirdTapWithinWindow() {
        var combo = GooseTwinComboTracker()
        func tap(_ ms: Int64) -> Bool { combo.record(nowMs: ms) }
        #expect(!tap(1_000))
        #expect(!tap(1_900)) // exactly the 900 ms window still counts
        #expect(tap(2_500))
        #expect(combo.count == 0 && combo.lastTapMs == -1) // reset after firing
        #expect(!tap(3_000))
        #expect(!tap(3_901)) // 901 ms gap: restarts at 1
        #expect(combo.count == 1)
    }

    @Test func comboWhisperIsDeadpanAndMetricGrounded() throws {
        let base = try GooseTwinSignalSnapshot(monotonicElapsedMs: 0, wallEpochSec: 0, civilDateIso: "2026-12-10", localMinuteOfDay: 600)
        #expect(GooseTwinComboWhisper.compile(nil, plan(.idlePerch)) == "honk · no live telemetry")
        #expect(GooseTwinComboWhisper.compile(base, plan(.offWrist)) == "off wrist · unscored")
        #expect(GooseTwinComboWhisper.compile(base, plan(.idlePerch)) == "honk · no score yet")
        var s = base
        s.chargePct = 66.5
        s.hrvRmssdMs = 48.49
        #expect(GooseTwinComboWhisper.compile(s, plan(.idlePerch)) == "67% · HRV 48 ms")
        s.hrvRmssdMs = nil
        s.dayStrain = 12.25
        #expect(GooseTwinComboWhisper.compile(s, plan(.sailingRegatta)) == "67% · 12.3 strain")
        s.liveBpm = 171
        #expect(GooseTwinComboWhisper.compile(s, plan(.z4Z5Sprint)) == "171 bpm · holding pace")
        s.sleepMinutes = 452
        #expect(GooseTwinComboWhisper.compile(s, plan(.sleepLoaf)) == "loaf · 7h 32m sleep")
        s.caffeineAtBedtimeMg = 95.2
        #expect(GooseTwinComboWhisper.compile(s, plan(.caffeinePeak)) == "95 mg caff · wide awake")
        #expect(GooseTwinComboWhisper.compile(s, plan(.postMealPeckGulp)) == "digesting · post-meal")
    }

    @Test func javaFormatRoundsShortestDigitsHalfUp() {
        #expect(GooseTwinComboWhisper.javaFixed1(12.25) == "12.3")
        #expect(GooseTwinComboWhisper.javaFixed1(0.15) == "0.2")
        #expect(GooseTwinComboWhisper.javaFixed1(9.96) == "10.0")
        #expect(GooseTwinComboWhisper.javaFixed1(3) == "3.0")
        #expect(GooseTwinComboWhisper.javaFixed1(-0.04) == "0.0")
        #expect(GooseTwinComboWhisper.kotlinRoundToInt(2.5) == 3 && GooseTwinComboWhisper.kotlinRoundToInt(-2.5) == -2)
    }

    @Test func modelPokesHonkThenComboAndWhispers() {
        let model = GooseTwinDialModel()
        model.comboWhisperText = "67% · HRV 48 ms"
        let t0 = Date(timeIntervalSinceReferenceDate: 1_000)
        #expect(model.poke(at: t0) == .honk)
        #expect(model.whisper?.text == GooseTwinTiming.honkWhisperText && model.whisper?.isCombo == false)
        #expect(model.honkStartedAt == t0 && model.bursts.start(.sonar) == t0)
        #expect(model.poke(at: t0.addingTimeInterval(0.4)) == .honk)
        #expect(model.poke(at: t0.addingTimeInterval(0.8)) == .combo)
        #expect(model.whisper?.text == "67% · HRV 48 ms" && model.whisper?.isCombo == true)
        #expect(model.whisper?.duration == GooseTwinTiming.comboWhisper)
        #expect(model.honkStartedAt == nil && model.bursts.start(.feather) != nil)
        #expect(model.pokeCount == 3)
        // A stale whisper clear (an older serial) never removes the newer line.
        model.clearWhisper(serial: 1)
        #expect(model.whisper != nil)
        model.clearWhisper(serial: model.whisper?.serial ?? -1)
        #expect(model.whisper == nil)
    }

    @Test func reduceMotionKeepsWhisperDropsBursts() {
        let model = GooseTwinDialModel()
        let t0 = Date(timeIntervalSinceReferenceDate: 50)
        model.poke(at: t0, reduceMotion: true)
        model.petRub(at: t0, reduceMotion: true)
        model.openPortal(at: t0, reduceMotion: true)
        #expect(model.whisper != nil)
        #expect(model.honkStartedAt == nil && model.motionDeadline == nil)
        for burst in GooseTwinBurst.allCases { #expect(model.bursts.start(burst) == nil) }
    }

    // MARK: Bursts and pose

    @Test func burstPoolIsBoundedAndEases() {
        var bursts = GooseTwinBursts()
        let t0 = Date(timeIntervalSinceReferenceDate: 0)
        #expect(bursts.progress(.sonar, at: t0) == -1 && bursts.deadline == nil)
        bursts.trigger(.sonar, at: t0)
        bursts.trigger(.sonar, at: t0.addingTimeInterval(0.2)) // a re-trigger restarts the same slot
        #expect(bursts.start(.sonar) == t0.addingTimeInterval(0.2))
        let mid = bursts.progress(.sonar, at: t0.addingTimeInterval(0.2 + 0.55))
        #expect(mid > 0.5 && mid < 1) // linear-out-slow-in is past halfway at half time
        #expect(bursts.progress(.sonar, at: t0.addingTimeInterval(0.2 + 1.1)) == -1)
        bursts.trigger(.portal, at: t0)
        #expect(bursts.deadline == t0.addingTimeInterval(0.2 + 1.1))
        #expect(GooseTwinBurst.allCases.map(\.duration) == [1.1, 0.52, 0.48, 0.36])
        #expect(MemoryLayout<GooseTwinBursts>.size <= 4 * MemoryLayout<Date?>.stride)
    }

    @Test func modelExpiresFinishedMotion() {
        let model = GooseTwinDialModel()
        let t0 = Date(timeIntervalSinceReferenceDate: 10)
        model.poke(at: t0)
        #expect(model.motionDeadline == t0.addingTimeInterval(1.1))
        model.expire(now: t0.addingTimeInterval(0.5))
        #expect(model.honkStartedAt != nil) // 0.5 s < 6 x 125 ms
        model.expire(now: t0.addingTimeInterval(2))
        #expect(model.honkStartedAt == nil && model.motionDeadline == nil)
    }

    @Test func clockLatchesIdleAndCountsHonkFrames() {
        #expect(GooseTwinClock.tick(.idlePerch, elapsed: 13.9) == 0)
        #expect(GooseTwinClock.tick(.idlePerch, elapsed: 14.25) == 1)
        #expect(GooseTwinClock.tick(.idlePerch, elapsed: 15.19) == 4) // micro frames at 14.24, 14.48, 14.72, 14.96, 15.20
        #expect(GooseTwinClock.tick(.idlePerch, elapsed: 15.21) == 5)
        #expect(GooseTwinClock.tick(.idlePerch, elapsed: 15.21 + 13) == 5) // latched again
        #expect(GooseTwinClock.tick(.z4Z5Sprint, elapsed: 1) == 8)
        #expect(GooseTwinClock.tick(.offWristSignpost, elapsed: 9) == 0)
        #expect(GooseTwinClock.idleLifeTick(elapsed: 3.3) == 2)
        #expect(GooseTwinClock.honkFramesLeft(sinceHonk: 0) == 6)
        #expect(GooseTwinClock.honkFramesLeft(sinceHonk: 0.13) == 5)
        #expect(GooseTwinClock.honkFramesLeft(sinceHonk: 0.75) == 0)
        #expect(GooseTwinClock.honkFramesLeft(sinceHonk: nil) == 0)
    }

    @Test func poseMatchesKotlinMonolithRules() {
        let honk = GooseTwinPose.resolve(base: .idlePerch, tick: 0, idleLifeTick: 0, honkFramesLeft: 4, featherProgress: -1, petProgress: -1,
                                         crouching: false, reduceMotion: false)
        #expect(honk.anim == .honkJump && honk.frame == 2 && honk.charY == -4)
        let flap = GooseTwinPose.resolve(base: .idlePerch, tick: 0, idleLifeTick: 0, honkFramesLeft: 4, featherProgress: 0.2,
                                         petProgress: -1, crouching: false, reduceMotion: false)
        #expect(flap.anim == .chalkClap && flap.comboFlap && flap.frame == 1 && flap.charY == 0)
        let crouch = GooseTwinPose.resolve(base: .waddle, tick: 5, idleLifeTick: 1, honkFramesLeft: 0, featherProgress: -1,
                                           petProgress: 0.3, crouching: true, gazeX: 5, gazeY: -3, reduceMotion: false)
        #expect(crouch.anim == .waddle && crouch.frame == 1 && crouch.charX == 2 && crouch.charY == -1 - 1 + 2 && crouch.petActive)
        let idle = GooseTwinPose.resolve(base: .idlePerch, tick: 0, idleLifeTick: 11, honkFramesLeft: 0, featherProgress: -1,
                                         petProgress: -1, crouching: false, reduceMotion: false)
        #expect(idle.frame == 3 && idle.charY == -1) // the idle micro-life frame and bob
        let calm = GooseTwinPose.resolve(base: .honkJump, tick: 0, idleLifeTick: 0, honkFramesLeft: 0, featherProgress: 0.2,
                                         petProgress: 0.2, crouching: true, reduceMotion: true)
        #expect(calm.anim == .idlePerch && calm.charY == 0 && !calm.comboFlap && !calm.blink)
    }

    // MARK: Crouch-then-leap

    @Test func pressTrackerCrouchesThenLeaps() {
        #expect(GooseTwinTiming.crouchOnsetMs == 120)
        var t = GooseTwinPressTracker(hasLongPress: true)
        func held(_ ms: Int64) -> [GooseTwinPressTracker.Event] { t.held(elapsedMs: ms) }
        func up() -> [GooseTwinPressTracker.Event] { t.up() }
        func moved(_ dx: Double, _ dy: Double) -> [GooseTwinPressTracker.Event] { t.moved(dx: dx, dy: dy, slop: 8) }
        func cancel() -> [GooseTwinPressTracker.Event] { t.cancel() }
        t.down()
        #expect(held(60).isEmpty)
        #expect(held(120) == [.crouch(true)])
        #expect(held(500) == [.crouch(false), .longPress])
        #expect(up().isEmpty) // no tap after the leap
        t.down()
        #expect(held(120) == [.crouch(true)])
        #expect(up() == [.crouch(false), .tap])
    }

    @Test func pressTrackerWithoutPondDoorNeverCrouches() {
        var t = GooseTwinPressTracker(hasLongPress: false)
        func held(_ ms: Int64) -> [GooseTwinPressTracker.Event] { t.held(elapsedMs: ms) }
        func up() -> [GooseTwinPressTracker.Event] { t.up() }
        func moved(_ dx: Double, _ dy: Double) -> [GooseTwinPressTracker.Event] { t.moved(dx: dx, dy: dy, slop: 8) }
        func cancel() -> [GooseTwinPressTracker.Event] { t.cancel() }
        t.down()
        #expect(held(120).isEmpty && held(900).isEmpty)
        #expect(up() == [.tap])
    }

    @Test func pressTrackerPetsAndYieldsVerticalStrokes() {
        var t = GooseTwinPressTracker(hasLongPress: true)
        func held(_ ms: Int64) -> [GooseTwinPressTracker.Event] { t.held(elapsedMs: ms) }
        func up() -> [GooseTwinPressTracker.Event] { t.up() }
        func moved(_ dx: Double, _ dy: Double) -> [GooseTwinPressTracker.Event] { t.moved(dx: dx, dy: dy, slop: 8) }
        func cancel() -> [GooseTwinPressTracker.Event] { t.cancel() }
        t.down()
        _ = t.held(elapsedMs: 120)
        #expect(moved(12, 2) == [.crouch(false), .petRub])
        #expect(held(500).isEmpty) // a pet never leaps
        #expect(up().isEmpty)
        t.down()
        #expect(moved(1, 14).isEmpty)
        #expect(up().isEmpty) // a vertical stroke is the scroll's, not a tap
        t.down()
        #expect(cancel().isEmpty)
        #expect(!t.isDown)
    }

    @Test func pondDoorGestureOnlyWithAPond() throws {
        let atlas = try Self.atlas("goose_twin_atlas")
        let sprites = GooseTwinSpriteCache(atlas: atlas, roles: .dark)
        let scenePlan = plan(.idlePerch, loop: .idlePerch, sockets: [.head: .captainsHat])

        // Arm 1 (`onOpenPond` present): mount dial, verify long press opens the pond once and accessibility leap action does the same.
        let modelWithPond = GooseTwinDialModel()
        modelWithPond.apply(scenePlan)
        var pondOpensWithDoor = 0
        var honksWithDoor = 0
        var cuesWithDoor: [GoosePiezoPatch] = []
        let viewWithPond = GooseTwinDialApertureView(
            model: modelWithPond,
            sprites: sprites,
            onOpenPond: { pondOpensWithDoor += 1 },
            onHonk: { honksWithDoor += 1 },
            onPiezoCue: { cuesWithDoor.append($0) }
        )
        #expect(ImageRenderer(content: viewWithPond.environment(\.gooseTheme, .standard)).cgImage != nil)

        let actionsWithPond = GooseTwinActions(
            model: modelWithPond,
            reduceMotion: false,
            onOpenPond: { pondOpensWithDoor += 1 },
            onHonk: { honksWithDoor += 1 },
            onCombo: nil,
            onPetRub: nil,
            onPiezoCue: { cuesWithDoor.append($0) }
        )
        #expect(actionsWithPond.hasPondDoor)
        var trackerWithPond = GooseTwinPressTracker(hasLongPress: actionsWithPond.hasPondDoor)
        trackerWithPond.down()
        for event in trackerWithPond.held(elapsedMs: GooseTwinTiming.crouchOnsetMs) {
            if case .crouch(let on) = event { actionsWithPond.crouch(on) }
        }
        #expect(modelWithPond.crouching)
        for event in trackerWithPond.held(elapsedMs: GooseTwinTiming.longPressTimeoutMs) {
            switch event {
            case .crouch(let on): actionsWithPond.crouch(on)
            case .longPress: actionsWithPond.leap()
            default: break
            }
        }
        #expect(trackerWithPond.up().isEmpty)
        #expect(pondOpensWithDoor == 1 && !modelWithPond.crouching && honksWithDoor == 0)
        // Accessibility action ("Open Pocket Pond world") calls `actions.leap()`.
        actionsWithPond.leap()
        #expect(pondOpensWithDoor == 2 && cuesWithDoor == [.unlockChirp, .unlockChirp])

        // Arm 2 (negative control — `onOpenPond == nil` with identical scene values):
        // repeating the long-press gesture opens nothing, emits no portal burst, and the ordinary dial tap still works.
        let modelWithoutPond = GooseTwinDialModel()
        modelWithoutPond.apply(scenePlan)
        var pondOpensWithoutDoor = 0
        var honksWithoutDoor = 0
        var cuesWithoutDoor: [GoosePiezoPatch] = []
        let viewWithoutPond = GooseTwinDialApertureView(
            model: modelWithoutPond,
            sprites: sprites,
            onOpenPond: nil,
            onHonk: { honksWithoutDoor += 1 },
            onPiezoCue: { cuesWithoutDoor.append($0) }
        )
        #expect(ImageRenderer(content: viewWithoutPond.environment(\.gooseTheme, .standard)).cgImage != nil)

        let actionsWithoutPond = GooseTwinActions(
            model: modelWithoutPond,
            reduceMotion: false,
            onOpenPond: nil,
            onHonk: { honksWithoutDoor += 1 },
            onCombo: nil,
            onPetRub: nil,
            onPiezoCue: { cuesWithoutDoor.append($0) }
        )
        #expect(!actionsWithoutPond.hasPondDoor)
        var trackerWithoutPond = GooseTwinPressTracker(hasLongPress: actionsWithoutPond.hasPondDoor)
        trackerWithoutPond.down()
        #expect(trackerWithoutPond.held(elapsedMs: GooseTwinTiming.crouchOnsetMs).isEmpty)
        #expect(trackerWithoutPond.held(elapsedMs: GooseTwinTiming.longPressTimeoutMs).isEmpty)
        actionsWithoutPond.leap()
        #expect(pondOpensWithoutDoor == 0 && modelWithoutPond.bursts.start(.portal) == nil && cuesWithoutDoor.isEmpty)
        for event in trackerWithoutPond.up() {
            if case .tap = event { actionsWithoutPond.tap() }
        }
        #expect(pondOpensWithoutDoor == 0 && honksWithoutDoor == 1 && modelWithoutPond.pokeCount == 1)
        #expect(cuesWithoutDoor == [.classicHonk])
    }

    // MARK: Piezo

    @Test func piezoCuesFollowTheHost() {
        var cues: [GoosePiezoPatch] = []
        let model = GooseTwinDialModel()
        model.twinState = .sleepLoaf
        let actions = GooseTwinActions(model: model, reduceMotion: true, onOpenPond: {}, onHonk: nil, onCombo: nil, onPetRub: nil,
                                       onPiezoCue: { cues.append($0) })
        actions.tap()
        actions.pet()
        actions.leap()
        actions.tap()
        actions.tap() // third rapid tap: no combo handler, so the honk path runs again (Kotlin `onComboTap == null`)
        #expect(cues == [.sleepyMurmur, .happyCoo, .unlockChirp, .sleepyMurmur, .sleepyMurmur])
        var combos = 0
        let withCombo = GooseTwinActions(model: GooseTwinDialModel(), reduceMotion: true, onOpenPond: nil, onHonk: nil,
                                         onCombo: { combos += 1 }, onPetRub: nil, onPiezoCue: { cues.append($0) })
        withCombo.tap(); withCombo.tap(); withCombo.tap() // the third is the combo chirp
        #expect(Array(cues.suffix(3)) == [.classicHonk, .classicHonk, .unlockChirp] && combos == 1)
        cues.removeLast(3)
        #expect(GooseTwinPiezoCue.honk(state: .offWrist) == .offWristHonk)
        #expect(GooseTwinPiezoCue.honk(state: .caffeinePeak) == .espressoDoubleHonk)
        #expect(GooseTwinPiezoCue.honk(state: .idlePerch, transitionCue: .gachaponCrankClick) == .crankClick)
        let noDoor = GooseTwinActions(model: model, reduceMotion: true, onOpenPond: nil, onHonk: nil, onCombo: nil, onPetRub: nil,
                                      onPiezoCue: { cues.append($0) })
        noDoor.leap()
        #expect(cues.count == 5) // no pond, no leap, no chirp
    }

    // MARK: Props

    @Test func propsSitOnKotlinAnchors() {
        let word = GooseTwinAtlasLut.socketWord(.idlePerch, 0)
        // Captain's hat: head socket (23, 8), 16 px, offset (0, -3) -> top-left (15, -3).
        #expect(GooseTwinAtlasMapping.propOffset(.captainsHat, socketWord: word) == (15, -3))
        let beakX = GooseTwinAtlasLut.socketX(word, .beak), feetY = GooseTwinAtlasLut.socketY(word, .feet)
        #expect(GooseTwinAtlasMapping.propOffset(.mokaEspressoPot, socketWord: word, charX: 1, charY: 2) == (1 + max(28, beakX), 2 + feetY - 15))
        #expect(GooseTwinAtlasMapping.propOffset(.tinyKettlebell, socketWord: word) == (-10, feetY - 19))
        #expect(GooseTwinAtlasMapping.tintRole(.labGoggles) == (GooseTwinAtlasLut.propUsesSignalAccent(.labGoggles) ? .labActive : .copperWarning))
        #expect(GooseTwinAtlasMapping.prop(.occamsRazorCrest) == .popperMoltAura)
        #expect(GooseTwinAtlasMapping.anim(.honkJump) == .honkJump)
    }

    @Test func propsDrawInKotlinOrder() {
        let order = GooseTwinAtlasMapping.propsAboveCharacter(
            state: .sleepLoaf, sockets: [.head: .sleepCap, .back: .knittedBayerBlanket, .aura: .coachPeekBubble, .mount: .campfireChair],
            eyeOverlay: .labGoggles)
        #expect(order == [.knittedBlanket, .sleepCap, .labGoggles, .sleepZzzAura]) // mount draws under, coach bubble never
        #expect(GooseTwinAtlasMapping.propsAboveCharacter(state: .z4Z5Sprint, sockets: [:], eyeOverlay: nil) == [.speedLinesAura])
        #expect(GooseTwinAtlasMapping.propsAboveCharacter(state: .z4Z5Sprint, sockets: [.aura: .seaSprayAura], eyeOverlay: nil)
            == [.seaSprayAura])
        let model = GooseTwinDialModel()
        model.apply(plan(.postMealPeckGulp, loop: .postMealPeckGulp, sockets: [.beak: .sourdoughLoaf]))
        #expect(model.propsAboveCharacter == [.sourdoughLoaf, .breadBolus])
        #expect(model.anim == .postMealPeckGulp && model.stateLabel == "post meal peck gulp")
    }

    @Test func realAtlasPropsRasterPreTintedAndMono() throws {
        let atlas = try Self.atlas("goose_twin_atlas")
        let roles = GooseColorRoles.dark
        let cache = GooseTwinSpriteCache(atlas: atlas, roles: roles)
        for prop in TwinProp.allCases {
            let image = try #require(cache.prop(prop, 0), "\(prop)")
            #expect(image.width == GooseTwinAtlasLut.propSizePx(prop) && !image.shouldInterpolate)
            #expect(cache.propRim(prop, 0)?.width == GooseTwinAtlasLut.propSizePx(prop) + 2)
        }
        #expect(cache.frame(.waddle, 1, rows: 33)?.height == 33)
        // Mono collapses every signal role to content primary; colour keeps the role.
        #expect(cache.tint(.strain).b == roles.signalStrain)
        #expect(GooseTwinSpriteCache(atlas: atlas, roles: roles, mono: true).tint(.strain).b == roles.contentPrimary)
    }

    @Test func dialRendersWithRealAtlas() throws {
        let atlas = try Self.atlas("goose_twin_atlas")
        let model = GooseTwinDialModel()
        model.apply(plan(.sleepLoaf, loop: .sleepLoaf, sockets: [.head: .sleepCap, .back: .knittedBayerBlanket]))
        model.poke()
        let view = GooseTwinDialApertureView(model: model, sprites: GooseTwinSpriteCache(atlas: atlas, roles: .dark), onOpenPond: {})
        let renderer = ImageRenderer(content: view.environment(\.gooseTheme, .standard))
        renderer.scale = 3
        let image = try #require(renderer.cgImage)
        #expect(image.width == Int(GooseTwinDialApertureView.portholeDiameter * 3))
        #expect(try opaquePixelCount(image) > 400)
    }

    /// `showsWhisperLine` is the host's opt-out: by default the twin draws its whisper at the porthole's foot; with
    /// `false` (Today, which draws the words under the dial) the same twin, in the same state, draws no words. Both
    /// renders are otherwise identical (no burst under a reduced-motion poke, the loop on its first frame), so the
    /// whisper's own pixels are the whole difference, and the counts are equal again once the whisper clears.
    @Test func theWhisperLineOptOutDrawsNoWordsAndTheDefaultDrawsThem() throws {
        let atlas = try Self.atlas("goose_twin_atlas")
        let sprites = GooseTwinSpriteCache(atlas: atlas, roles: .dark)
        let model = GooseTwinDialModel()
        model.apply(plan(.idlePerch, loop: .idlePerch, sockets: [:]))
        _ = model.poke(reduceMotion: true)
        let whisper = try #require(model.whisper)
        func opaque(_ showsWhisperLine: Bool) throws -> Int {
            let view = GooseTwinDialApertureView(model: model, sprites: sprites, onOpenPond: {}, showsWhisperLine: showsWhisperLine)
            let renderer = ImageRenderer(content: view.environment(\.gooseTheme, .standard))
            renderer.scale = 3
            return try opaquePixelCount(try #require(renderer.cgImage))
        }
        let drawn = try opaque(true), hidden = try opaque(false)
        #expect(drawn - hidden >= 300, "default \(drawn) vs opted out \(hidden): the whisper's words are the difference")
        // Negative control: with the whisper cleared, the option changes nothing.
        model.clearWhisper(serial: whisper.serial)
        #expect(try opaque(true) == opaque(false))
    }

    // MARK: Pond

    @Test func landmarksIterateInDeclarationOrder() throws {
        let p = try #require(PondSceneProjection.create(width: 1179, height: 2556))
        var landmarks: [PondLandmarkId: PondLandmarkStatus] = [:]
        for id in PondLandmarkId.allCases.reversed() { landmarks[id] = PondLandmarkStatus(id: id, tier: 2, metricSummary: "", plaqueCopy: "") }
        let boxes = PondLiveGeometry.landmarkBoxes(p, landmarks)
        #expect(boxes.map(\.id) == PondLandmarkId.allCases)
        #expect(boxes.allSatisfy { $0.rect.width == GoosePondAtlasLut.landmarkCellPx * p.scale })
        // Locked slots are survey stakes.
        #expect(PondLiveGeometry.landmarkBoxes(p, [:]).allSatisfy { $0.rect.width == PondSpriteTile.surveyStake.sizePx * p.scale })

        // Place two synthetic overlapping landmarks at playable pond coordinates with frozen camera/time:
        // declaration/layer order selects the intended landmark at the equidistant overlap and determines top raster pixels,
        // while each non-overlap region independently selects its own item.
        let center = p.project(96, 70)
        let span = 96
        let anchorA = PondScenePoint(center.x - 16, center.y)
        let anchorB = PondScenePoint(center.x + 16, center.y)
        let boxA = PondLandmarkHitBox(id: .espressoShack, anchor: anchorA, rect: PondSceneRect.centered(anchorA, size: span))
        let boxB = PondLandmarkHitBox(id: .sailingPier, anchor: anchorB, rect: PondSceneRect.centered(anchorB, size: span))
        let offscreenGoose = PondSceneRect(left: -500, top: -500, width: 10, height: 10)

        let onlyAPoint = PondScenePoint(anchorA.x - 36, center.y)
        let onlyBPoint = PondScenePoint(anchorB.x + 36, center.y)
        let overlapPoint = PondScenePoint(center.x, center.y)

        let forwardOrder = [boxA, boxB]
        #expect(p.classify(onlyAPoint, minimumTouchPx: 1, goose: offscreenGoose, cameos: [], landmarks: forwardOrder) == .landmark(.espressoShack))
        #expect(p.classify(onlyBPoint, minimumTouchPx: 1, goose: offscreenGoose, cameos: [], landmarks: forwardOrder) == .landmark(.sailingPier))
        #expect(p.classify(overlapPoint, minimumTouchPx: 1, goose: offscreenGoose, cameos: [], landmarks: forwardOrder) == .landmark(.espressoShack))

        let tiles = GoosePondTileCache(tiles: try Self.atlas("goose_pond_tiles"), roles: .dark)
        let tileA = try #require(tiles.landmark(.espressoShack, tier: 2))
        let tileB = try #require(tiles.landmark(.sailingPier, tier: 3))
        func overlapRaster(_ layers: [(CGImage, CGRect)]) throws -> [UInt8] {
            let w = 64, h = 64
            var pixels = [UInt8](repeating: 0, count: w * h * 4)
            let space = try #require(CGColorSpace(name: CGColorSpace.sRGB))
            try pixels.withUnsafeMutableBytes { buf in
                let ctx = try #require(CGContext(
                    data: buf.baseAddress, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
                    space: space, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
                ))
                ctx.interpolationQuality = .none
                for (img, rect) in layers { ctx.draw(img, in: rect) }
            }
            return pixels
        }
        let rectA = CGRect(x: 4, y: 8, width: 48, height: 48)
        let rectB = CGRect(x: 12, y: 8, width: 48, height: 48)
        let forwardRaster = try overlapRaster([(tileA, rectA), (tileB, rectB)])

        // Negative control: reverse only the layer order at the exact same coordinates.
        // Non-overlap regions keep their own landmark hits while the overlap hit and top raster signature reverse.
        let reversedOrder = [boxB, boxA]
        #expect(p.classify(onlyAPoint, minimumTouchPx: 1, goose: offscreenGoose, cameos: [], landmarks: reversedOrder) == .landmark(.espressoShack))
        #expect(p.classify(onlyBPoint, minimumTouchPx: 1, goose: offscreenGoose, cameos: [], landmarks: reversedOrder) == .landmark(.sailingPier))
        #expect(p.classify(overlapPoint, minimumTouchPx: 1, goose: offscreenGoose, cameos: [], landmarks: reversedOrder) == .landmark(.sailingPier))
        let reversedRaster = try overlapRaster([(tileB, rectB), (tileA, rectA)])
        #expect(forwardRaster != reversedRaster)
    }

    @Test func reticlesFollowKotlinModes() {
        let locked = PondReticle.mode(.moonShrine, status: nil, focused: nil, near: nil)
        let open = PondLandmarkStatus(id: .moonShrine, tier: 1, metricSummary: "", plaqueCopy: "")
        #expect(locked == .surveyLocked)
        #expect(PondReticle.mode(.moonShrine, status: open, focused: nil, near: nil) == PondReticle.none)
        #expect(PondReticle.mode(.moonShrine, status: open, focused: nil, near: .moonShrine) == .surveyLocked)
        #expect(PondReticle.mode(.moonShrine, status: open, focused: .moonShrine, near: nil) == .focused)
        #expect(PondReticle.focused.alpha(tick: 7, reducedMotion: true) == 0.95)
        #expect(abs(PondReticle.surveyLocked.alpha(tick: 0, reducedMotion: false) - 0.70) < 1e-6)
    }

    @Test func cameosProjectOnlyWhenVisiting() throws {
        let p = try #require(PondSceneProjection.create(width: 1179, height: 2556))
        var w = PondWorldState()
        #expect(PondLiveGeometry.cameoRects(p, world: w, hasTiles: true).isEmpty)
        w.cameoSpecies = .perthBlackSwan
        w.hasCompanionFrog = true
        let rects = PondLiveGeometry.cameoRects(p, world: w, hasTiles: true)
        #expect(rects.count == 2 && rects[0].width == 24 * p.scale && rects[1].width == 12 * p.scale)
        #expect(rects[0] == PondSceneRect.centered(p.project(w.cameoX, w.cameoY), size: 24 * p.scale))
        #expect(PondLiveGeometry.cameoRects(p, world: w, hasTiles: false).isEmpty) // nothing drawn, nothing to tap
    }

    @Test func swimWakeRingIsBoundedAndAges() {
        var ring = PondSwimWakeRing()
        var state = PondWorldState()
        state.isSwimming = true
        var x: Float = 60
        for _ in 0..<40 {
            let prev = x
            x += 1
            state.gooseX = x
            ring.step(from: prev, state.gooseY, to: state)
        }
        // 40 swum ticks: the 14-slot ring holds only the 11 wakes young enough to draw (ages 0...10).
        #expect(ring.activeCount == PondSwimWakeRing.maxAgeTicks + 1)
        #expect(ring.age.count == PondSwimWakeRing.capacity && ring.age.max() == PondSwimWakeRing.maxAgeTicks)
        // Standing still lays nothing and every wake ages out after 10 ticks.
        for _ in 0..<11 { ring.step(from: x, state.gooseY, to: state) }
        #expect(ring.activeCount == 0)
        // Walking on land lays no wake.
        state.isSwimming = false
        ring.step(from: 0, 0, to: state)
        #expect(ring.activeCount == 0)
        #expect(PondSwimWakeRing.alpha(age: 0, reducedMotion: false) == 0.68)
        #expect(PondSwimWakeRing.alpha(age: 10, reducedMotion: false) == 0.10)
        #expect(PondSwimWakeRing.alpha(age: 3, reducedMotion: true) == 0.30)
    }

    @Test func wakeArmsTrailBehindTheHeading() {
        var ring = PondSwimWakeRing()
        var state = PondWorldState()
        state.isSwimming = true
        state.gooseX = 100
        state.gooseY = 70
        ring.step(from: 99, 70, to: state) // heading east
        let arms = ring.arms(0, step: 1)
        #expect(arms.left.x < 100 && arms.right.x < 100) // both arms behind (west of) the goose
        #expect(arms.left.y < 70 && arms.right.y > 70 || arms.left.y > 70 && arms.right.y < 70)
    }

    @Test func modelLaysWakesFromWorldTicks() {
        let model = GoosePondSceneModel()
        var w = PondWorldState()
        w.isSwimming = true
        model.apply(world: w)
        #expect(model.wakes.activeCount == 0)
        w.gooseX += 2
        w.tick += 1
        model.apply(world: w)
        #expect(model.wakes.activeCount == 1 && model.goose == PondScenePoint(w.gooseX, w.gooseY))
    }

    @Test func pondOutfitFollowsEffectivePlan() {
        let model = GoosePondSceneModel()
        model.plan = plan(.idlePerch, sockets: [.mount: .tackingDinghyMount, .head: .captainsHat])
        #expect(model.outfit == nil) // no world yet
        var w = PondWorldState()
        model.apply(world: w)
        #expect(model.outfit?.mount == .tackingDinghy && model.outfit?.propsAbove == [.captainsHat])
        w.isSwimming = true
        model.apply(world: w)
        #expect(model.outfit?.mount == nil) // swimming sheds land mounts
    }

    @Test func weatherIsDeterministicAndCalmWhenFrozen() {
        #expect(PondWeather.still.next == .breeze && PondWeather.breeze.next == .rain && PondWeather.rain.next == .still)
        #expect(PondWeatherLayout.dropCount(.still) == 0 && PondWeatherLayout.dropCount(.breeze) == 12
            && PondWeatherLayout.dropCount(.rain) == 32)
        let a = PondWeatherLayout.drop(5, weather: .rain, tick: 9, playColumns: 180, playRows: 300) { _, _ in true }
        let b = PondWeatherLayout.drop(5, weather: .rain, tick: 9, playColumns: 180, playRows: 300) { _, _ in true }
        #expect(a == b)
        #expect(a.column == (5 * 73 + 18) % 180 && a.row == (5 * 47 + 63) % 300 && a.slant == (-1, 1))
        #expect(a.splashes == ((9 + 5) % 4 == 0))
        let dry = PondWeatherLayout.drop(3, weather: .rain, tick: 1, playColumns: 180, playRows: 300) { _, _ in false }
        #expect(!dry.splashes) // rain only splashes on water
        let breeze = PondWeatherLayout.drop(2, weather: .breeze, tick: 0, playColumns: 180, playRows: 300) { _, _ in true }
        #expect(breeze.slant == (1, 0) && breeze.row == 94 && !breeze.splashes)
        #expect(PondWeatherLayout.inkAlpha(.rain) == 0.38 && PondWeatherLayout.inkAlpha(.breeze) == 0.24)
    }

    @Test func pondTilesCutEveryLandmarkTierAndSprite() throws {
        let tiles = GoosePondTileCache(tiles: try Self.atlas("goose_pond_tiles"), roles: .dark)
        for id in PondLandmarkId.allCases {
            for tier in 1...3 { #expect(tiles.landmark(id, tier: tier)?.width == GoosePondAtlasLut.landmarkCellPx, "\(id) \(tier)") }
        }
        for tile in PondSpriteTile.allCases {
            for frame in 0..<tile.frameCount { #expect(tiles.sprite(tile, frame: frame)?.width == tile.sizePx, "\(tile)") }
        }
        let tint = GooseColorRoles.dark.signalLabActive
        #expect(tiles.rippleSprite(frame: 2, tint: tint)?.width == PondSpriteTile.tapWaterRipple.sizePx)
        #expect(GoosePondTileCache.rippleTint(.dark, tint).b == tint)
        #expect(RGBA8(argb: 0x80FF_2010) == RGBA8(rasterPixel: 0xFF20_1080))
    }

    @Test func pondRendersLivingWorld() throws {
        let roles = GooseColorRoles.dark
        let model = GoosePondSceneModel(isNight: true)
        model.landmarks = [.espressoShack: PondLandmarkStatus(id: .espressoShack, tier: 2, metricSummary: "", plaqueCopy: ""),
                           .sailingPier: PondLandmarkStatus(id: .sailingPier, tier: 1, metricSummary: "", plaqueCopy: "")]
        model.ecology = .high
        model.weather = .rain
        model.plan = plan(.idlePerch, sockets: [.head: .captainsHat])
        var w = PondWorldState()
        w.cameoSpecies = .lilypadFrog
        w.isSwimming = true
        model.apply(world: w)
        w.gooseX += 3
        w.facingDir = -1
        model.apply(world: w)
        let sprites = GooseTwinSpriteCache(atlas: try Self.atlas("goose_twin_atlas"), roles: roles)
        let tiles = GoosePondTileCache(tiles: try Self.atlas("goose_pond_tiles"), roles: roles)
        let p = try #require(PondSceneProjection.create(width: 780, height: 600))
        // The life layer alone (the terrain bakes asynchronously): landmarks, cameo, wakes, weather and goose all draw.
        let life = PondLifeLayer(model: model, projection: p, sprites: sprites, tiles: tiles).frame(width: 390, height: 300)
        let renderer = ImageRenderer(content: life.environment(\.gooseTheme, .standard))
        renderer.scale = 2
        let image = try #require(renderer.cgImage)
        #expect(try opaquePixelCount(image) > 2_000)
        let bare = ImageRenderer(content: PondLifeLayer(model: GoosePondSceneModel(), projection: p, sprites: nil, tiles: nil)
            .frame(width: 390, height: 300).environment(\.gooseTheme, .standard))
        bare.scale = 2
        #expect(try opaquePixelCount(try #require(bare.cgImage)) < opaquePixelCount(image))
        _ = GoosePondSceneView(model: model, sprites: sprites, tiles: tiles)
    }

    // MARK: R6-04b (D47)

    /// D47-1 nit 3: a nil or blank combo line whispers nothing; without a combo handler the combo replays the honk path.
    @Test func comboWhisperNeedsNonBlankTextAndRefiresHonkWithoutHandler() {
        let t0 = Date(timeIntervalSinceReferenceDate: 1_000)
        func combo(_ text: String?, refire: Bool) -> GooseTwinDialModel {
            let model = GooseTwinDialModel()
            model.comboWhisperText = text
            model.poke(at: t0, refireHonkOnCombo: refire)
            model.poke(at: t0.addingTimeInterval(0.3), refireHonkOnCombo: refire)
            #expect(model.poke(at: t0.addingTimeInterval(0.6), refireHonkOnCombo: refire) == .combo)
            return model
        }
        for text in [nil, "", "  \n "] {
            let quiet = combo(text, refire: false)
            #expect(quiet.whisper == nil, "never the honk line for a missing combo line")
            #expect(quiet.honkStartedAt == nil && quiet.bursts.progress(.feather, at: t0.addingTimeInterval(0.6)) >= 0)
            let refired = combo(text, refire: true)
            #expect(refired.whisper?.text == GooseTwinTiming.honkWhisperText && refired.whisper?.isCombo == false)
            #expect(refired.honkStartedAt == t0.addingTimeInterval(0.6))
            #expect(refired.bursts.progress(.sonar, at: t0.addingTimeInterval(0.6)) >= 0)
        }
        let spoken = combo("67% · HRV 48 ms", refire: true)
        #expect(spoken.whisper?.text == "67% · HRV 48 ms" && spoken.whisper?.isCombo == true)
        #expect(spoken.honkStartedAt != nil) // jump frames still replay
    }

    /// D47-1 nit 4: the host's honk handler applies the post-tap plan before the honk cue is resolved.
    @Test func honkCueResolvesAgainstThePostTapPlan() {
        var cues: [GoosePiezoPatch] = []
        let model = GooseTwinDialModel()
        model.twinState = .idlePerch
        let actions = GooseTwinActions(model: model, reduceMotion: true, onOpenPond: nil,
                                       onHonk: { model.twinState = .caffeinePeak }, onCombo: nil, onPetRub: nil,
                                       onPiezoCue: { cues.append($0) })
        actions.tap()
        #expect(cues == [.espressoDoubleHonk])
    }

    /// D47-1 nit 7: Kotlin `maxOf` is NaN when either side is; the combo line then shows no caffeine number.
    @Test func caffeineMaxOfPropagatesNaN() throws {
        #expect(GooseTwinComboWhisper.kotlinMaxOf(.nan, 80).isNaN)
        #expect(GooseTwinComboWhisper.kotlinMaxOf(80, .nan).isNaN)
        #expect(GooseTwinComboWhisper.kotlinMaxOf(40, 80) == 80)
        let caffeinated = plan(.caffeinePeak)
        let snap = try GooseTwinSignalSnapshot(monotonicElapsedMs: 0, wallEpochSec: 0, civilDateIso: "2026-12-10",
                                               localMinuteOfDay: 600, caffeineActiveNowMg: 0, caffeineAtBedtimeMg: 120)
        #expect(GooseTwinComboWhisper.compile(snap, caffeinated) == "120 mg caff · wide awake")
    }

    /// D47-2 nit 1: the dial wakes only when a frame changes. Idle perch: the 1.6 s life tick through the 14 s latch, then
    /// each 240 ms micro frame (the first micro frame repeats the latched one, so the latch end itself draws nothing new);
    /// a burst runs at the burst rate; paused yields its start and stops.
    @Test func dialFrameScheduleYieldsExactFrameChanges() {
        let epoch = Date(timeIntervalSinceReferenceDate: 800_000_000)
        func offsets(_ cadence: GooseTwinFrameSchedule.Cadence, count: Int, from start: Date? = nil) -> [Double] {
            let entries = GooseTwinFrameSchedule(epoch: epoch, cadence: cadence).entries(from: start ?? epoch, mode: .normal)
            return entries.prefix(count).map { ($0.timeIntervalSince(epoch) * 1_000).rounded() / 1_000 }
        }
        let lead = GooseTwinFrameSchedule.boundaryLead
        let latch = offsets(.loop(.idlePerch), count: 16)
        let expected = [0.0, 1.6, 3.2, 4.8, 6.4, 8.0, 9.6, 11.2, 12.8, 14.24, 14.4, 14.48, 14.72, 14.96, 15.2, 16.0]
        func ms(_ x: Double) -> Double { (x * 1_000).rounded() / 1_000 }
        #expect(latch == expected.enumerated().map { $0.offset == 0 ? 0 : ms($0.element + lead) })
        // Every entry inside the latch is a life tick: 0 loop frames in the 14 s still.
        #expect(latch.filter { $0 > 0 && $0 < 14 }.allSatisfy { abs((($0 - lead) / 1.6).rounded() * 1.6 - ($0 - lead)) < 1e-6 })
        // Each entry really changes the drawn frame (tick or life tick).
        for t in latch.dropFirst() {
            let before = t - lead - 0.01, after = t
            let changed = GooseTwinClock.tick(.idlePerch, elapsed: before) != GooseTwinClock.tick(.idlePerch, elapsed: after)
                || GooseTwinClock.idleLifeTick(elapsed: before) != GooseTwinClock.idleLifeTick(elapsed: after)
            #expect(changed, "entry \(t) draws the same frame (tick \(GooseTwinClock.tick(.idlePerch, elapsed: before)) / \(GooseTwinClock.tick(.idlePerch, elapsed: after)), life \(GooseTwinClock.idleLifeTick(elapsed: before)) / \(GooseTwinClock.idleLifeTick(elapsed: after)))")
        }
        // The second cycle repeats the pattern, 15.2 s later.
        #expect(offsets(.loop(.idlePerch), count: 3, from: epoch.addingTimeInterval(28.9 + lead)) == [28.901, 29.441, 29.681])
        let burst = offsets(.burst, count: 4, from: epoch)
        #expect(burst == [0, 0.017, 0.033, 0.05])
        #expect(offsets(.paused, count: 5) == [0])
        // A non-latched loop wakes per loop frame and per life tick.
        let fps = Double(TwinBaseAnim.waddle.defaultFps)
        let waddle = offsets(.loop(.waddle), count: 3)
        #expect(waddle == [0, ((1 / fps) * 1_000).rounded() / 1_000 + lead, ((2 / fps) * 1_000).rounded() / 1_000 + lead])
    }

    private func opaquePixelCount(_ image: CGImage) throws -> Int {
        let w = image.width, h = image.height
        var bytes = [UInt8](repeating: 0, count: w * h * 4)
        let space = try #require(CGColorSpace(name: CGColorSpace.sRGB))
        try bytes.withUnsafeMutableBytes { buf in
            let ctx = try #require(CGContext(data: buf.baseAddress, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4, space: space,
                                             bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
            ctx.draw(image, in: CGRect(x: 0, y: 0, width: w, height: h))
        }
        return stride(from: 3, to: bytes.count, by: 4).reduce(0) { $0 + (bytes[$1] > 0 ? 1 : 0) }
    }
}
