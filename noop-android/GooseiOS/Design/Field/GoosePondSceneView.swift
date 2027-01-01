import GooseAppState
import GooseBiohack
import Observation
import SwiftUI

/// One tap or drag ripple on the pond, in world units.
struct PondRipple: Equatable, Sendable {
    let worldX: Float
    let worldY: Float
    let start: Date
}

/// Live Pocket Pond state the host drives from physiology and the twin. Only the life layer reads it.
@Observable
@MainActor
final class GoosePondSceneModel {
    var isNight: Bool
    /// `bioluminescentColor`: the physiological tint (recovery band, lab signal...). `nil` uses `signalLabActive`.
    var bioluminescent: RGBA8?
    /// Leica 1-bit mode: every tint collapses to `contentPrimary`.
    var mono: Bool
    var gooseAnim: TwinBaseAnim = .idlePerch
    /// The goose's feet, in world units (192 x 120).
    var goose = PondScenePoint(GoosePondWorldEngine.keyholeGooseFootX, GoosePondWorldEngine.keyholeGooseFootY)
    private(set) var ripples: [PondRipple] = []
    /// The `GoosePondWorldEngine` state the host steps every world tick; `nil` keeps the keyhole goose at `goose`.
    private(set) var world: PondWorldState?
    /// Landmark unlocks (`projectLandmarks`). Drawn in `PondLandmarkId.allCases` order, never dictionary order.
    var landmarks: [PondLandmarkId: PondLandmarkStatus] = [:] { didSet { refreshOutfit() } }
    /// The twin plan the pond goose dresses from (`effectivePondRenderPlan`); `nil` draws it bare.
    var plan: TwinRenderPlan? { didSet { refreshOutfit() } }
    /// `effectivePondRenderPlan` and its prop draw order, derived once per world tick rather than per frame.
    private(set) var outfit: PondGooseOutfit?
    /// `resolveEcologyTier`: how many lily pads and reeds grow. `nil` grows none.
    var ecology: PondEcologyTier?
    /// The inspector's focused landmark (a Leica reticle around it).
    var focusedLandmark: PondLandmarkId?
    var weather: PondWeather = .still
    private(set) var wakes = PondSwimWakeRing()

    /// Ripples kept at once (`holder.rippleCapacity` spirit: bounded, oldest first out).
    static let rippleCapacity = 8
    /// `TAP_RIPPLE_TICKS` world ticks of `worldTickPeriodMs`.
    static var rippleLifetime: TimeInterval {
        Double(GoosePondWorldEngine.tapRippleTicks) * Double(GoosePondWorldEngine.worldTickPeriodMs) / 1000
    }

    init(isNight: Bool = false, bioluminescent: RGBA8? = nil, mono: Bool = false) {
        self.isNight = isNight
        self.bioluminescent = bioluminescent
        self.mono = mono
    }

    /// One world tick from the engine: moves the goose and lays its swim wake (`recordSwimWakeIfMoved`).
    func apply(world next: PondWorldState) {
        if let prev = world {
            wakes.step(from: prev.gooseX, prev.gooseY, to: next)
        } else {
            wakes.clear()
        }
        world = next
        goose = PondScenePoint(next.gooseX, next.gooseY)
        refreshOutfit()
    }

    private func refreshOutfit() {
        guard let plan, let world else { return outfit = nil }
        outfit = PondGooseOutfit(GoosePondWorldEngine.effectivePondRenderPlan(plan, world, landmarks))
    }

    /// The pond's weather toggle: Still -> Breeze -> Rain -> Still.
    func cycleWeather() { weather = weather.next }

    func addRipple(_ world: PondScenePoint, at date: Date = Date()) {
        ripples.append(PondRipple(worldX: world.x, worldY: world.y, start: date))
        if ripples.count > Self.rippleCapacity { ripples.removeFirst(ripples.count - Self.rippleCapacity) }
    }

    func pruneRipples(now: Date = Date()) {
        ripples.removeAll { now.timeIntervalSince($0.start) >= Self.rippleLifetime }
    }

    /// `resolvePondRippleTint`.
    func rippleTint(_ roles: GooseColorRoles) -> RGBA8 {
        mono ? roles.contentPrimary : (bioluminescent ?? roles.signalLabActive)
    }
}

/// The Optical Obsidian terrain for one pond size: palette codes from `GoosePondBackdropRaster`, baked to pixels with
/// `bakeObsidianPondTerrainArgb` (GoosePondScene.kt:136). Pure and `Sendable`, so it runs off the main actor.
struct PondTerrainBake: Sendable, Equatable {
    struct Key: Hashable, Sendable {
        let width: Int
        let height: Int
        let night: Bool
        let mono: Bool
        let pureOled: Bool
        let tint: RGBA8
    }

    let projection: PondSceneProjection
    let pixels: ArgbPixels

    /// Returns `nil` for an empty size, or as soon as the calling task is cancelled (checked per raster row).
    static func bake(_ key: Key, roles: GooseColorRoles) -> PondTerrainBake? {
        guard let p = PondSceneProjection.create(width: key.width, height: key.height),
              let codes = try? GoosePondBackdropRaster.rasterize(p, night: key.night, checkActive: { try Task.checkCancellation() })
        else { return nil }
        let cols = p.columns, rows = p.rows
        var out = [UInt32](repeating: 0, count: cols * rows)
        let void = roles.surfaceVoid
        let graticule = GooseRaster.lerpArgb(void, roles.borderGraticule, key.mono ? 0.55 : 0.42)
        let shoreTint = key.mono ? roles.contentPrimary : key.tint
        let shore = GooseRaster.lerpArgb(void, shoreTint, key.pureOled ? 0.24 : 0.32)
        let crest = GooseRaster.lerpArgb(void, shoreTint, key.mono ? 0.22 : 0.16)
        let star = GooseRaster.lerpArgb(void, roles.contentSecondary, key.pureOled ? 0.46 : 0.62)
        let sunCore = GooseRaster.lerpArgb(void, key.mono ? roles.contentPrimary : roles.signalWarning, key.pureOled ? 0.36 : 0.48)
        let horizon = p.horizonRow
        for row in 0..<min(p.playRows, rows) {
            if Task.isCancelled { return nil }
            for col in 0..<min(p.playColumns, cols) {
                let idx = row * cols + col
                let code = idx < codes.count ? Int(codes[idx]) : 0
                if row < horizon {
                    if code >= 2 { out[idx] = !key.night && code >= 3 ? sunCore : star }
                    continue
                }
                if row == horizon {
                    if col & 1 == 0 { out[idx] = graticule }
                    continue
                }
                let point = p.worldAtCell(col, row)
                let depth = GoosePondWorldEngine.pondSignedDepth(point.x, point.y)
                if depth >= 0.001 && depth <= 0.075 {
                    if depth < 0.036 || (col + row) & 1 == 0 { out[idx] = shore }
                } else if depth > 0.075 {
                    let isCrest = !key.pureOled && row % 7 == 0 && floorMod(col + row * 3, 17) < 2
                    if isCrest { out[idx] = crest }
                } else {
                    let neg = -depth
                    let contour = ((0.14...0.162).contains(neg) || (0.36...0.382).contains(neg)) && (col + row) % 3 == 0
                    let footpath = point.y >= 34 && (0.22...0.31).contains(neg) && (col + row) % 4 == 0 && floorMod(col * 5 + row * 7, 5) == 0
                    let dayHighlight = !key.night && !key.pureOled && code >= 2 && (col ^ row) & 3 == 0
                    if contour || footpath || dayHighlight { out[idx] = graticule }
                }
            }
        }
        return PondTerrainBake(projection: p, pixels: ArgbPixels(width: cols, height: rows, pixels: out))
    }

    private static func floorMod(_ a: Int, _ n: Int) -> Int { ((a % n) + n) % n }
}

/// Pocket Pond (`GoosePondScene`): pre-baked obsidian terrain, a lagoon bloom, shoreline fireflies, the goose, and
/// radial-gradient ripples wherever the pond is tapped or stroked.
struct GoosePondSceneView: View {
    let model: GoosePondSceneModel
    /// The twin sprites, shared with the Today dial; `nil` draws the pond without the goose.
    var sprites: GooseTwinSpriteCache?
    /// `goose_pond_tiles.png`, pre-tinted; `nil` draws no landmarks, cameos, flora or dinghy.
    var tiles: GoosePondTileCache?
    var onGoosePoke: (() -> Void)?
    /// A tap on a landmark or the visiting cameo (the host runs `tapLandmark` / `tapCameo`).
    var onLandmarkTap: ((PondLandmarkId) -> Void)?
    var onCameoTap: (() -> Void)?

    @Environment(\.gooseTheme) private var theme
    @Environment(\.displayScale) private var displayScale
    @State private var terrain: PondTerrainBake?
    @State private var terrainImage: CGImage?

    var body: some View {
        GeometryReader { geo in
            let key = PondTerrainBake.Key(width: Int((geo.size.width * displayScale).rounded()),
                                          height: Int((geo.size.height * displayScale).rounded()),
                                          night: model.isNight, mono: model.mono, pureOled: theme.pureOled,
                                          tint: model.rippleTint(theme.roles))
            ZStack(alignment: .topLeading) {
                theme.void
                if let terrainImage, let terrain {
                    PondTerrainLayer(image: terrainImage, projection: terrain.projection)
                        .equatable()
                    PondLifeLayer(model: model, projection: terrain.projection, sprites: sprites, tiles: tiles)
                    if tiles != nil {
                        PondLandmarkLabels(projection: terrain.projection, landmarks: model.landmarks, width: geo.size.width)
                    }
                }
            }
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0).onChanged { handle($0, terrain?.projection) })
            .task(id: key) { await rebake(key) }
        }
        .ignoresSafeArea()
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Pocket Pond, \(model.isNight ? "night" : "day")\(weatherLabel)")
        .accessibilityAction(named: "Poke the goose") { onGoosePoke?() }
        .accessibilityAction(named: "Change weather") { model.cycleWeather() }
    }

    private var weatherLabel: String {
        switch model.weather {
        case .still: ""
        case .breeze: ", breeze"
        case .rain: ", rain"
        }
    }

    private func rebake(_ key: PondTerrainBake.Key) async {
        let roles = theme.roles
        // `Task.detached` does not inherit cancellation: forward it, so a superseded size (rotation, split view) stops.
        let work = Task.detached(priority: .userInitiated) { PondTerrainBake.bake(key, roles: roles) }
        let bake = await withTaskCancellationHandler { await work.value } onCancel: { work.cancel() }
        guard !Task.isCancelled else { return }
        terrain = bake
        terrainImage = bake.flatMap { GooseRaster.makeImage($0.pixels) }
    }

    /// A touch-down or stroke on water ripples there; a touch on the goose pokes it (`classifyPondSceneTap`).
    private func handle(_ value: DragGesture.Value, _ projection: PondSceneProjection?) {
        guard let p = projection else { return }
        let px = PondScenePoint(Float(value.location.x * displayScale), Float(value.location.y * displayScale))
        let isDown = value.translation == .zero
        if isDown {
            let touch = Float(GooseSpacing.touchTarget * displayScale)
            let hit = p.classify(px, minimumTouchPx: touch, goose: PondLiveGeometry.gooseRect(p, model: model),
                                 cameos: PondLiveGeometry.cameoRects(p, world: model.world, hasTiles: tiles != nil),
                                 landmarks: tiles == nil ? [] : PondLiveGeometry.landmarkBoxes(p, model.landmarks))
            switch hit {
            case .goose?:
                onGoosePoke?()
                model.addRipple(model.goose)
            case .cameo?:
                onCameoTap?()
            case .landmark(let id)?:
                onLandmarkTap?(id)
            case .ground(let world)?:
                model.addRipple(world)
            default:
                break
            }
            return
        }
        // Strokes leave a wake: one ripple per stage texel travelled, bounded by the ripple capacity.
        if let last = model.ripples.last, Date().timeIntervalSince(last.start) < Double(GoosePondWorldEngine.worldTickPeriodMs) / 2000 {
            return
        }
        let (col, row) = p.cellAt(px)
        if p.isPlayable(col, row) { model.addRipple(p.worldAtCell(col, row)) }
    }
}

/// A short name under each unlocked landmark, so the pond's places read as places you can tap (D55 A13).
private struct PondLandmarkLabels: View {
    let projection: PondSceneProjection
    let landmarks: [PondLandmarkId: PondLandmarkStatus]
    let width: Double
    @Environment(\.displayScale) private var displayScale
    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let boxes = PondLiveGeometry.landmarkBoxes(projection, landmarks).filter { landmarks[$0.id] != nil }
        let edge = GooseSpacing.s4
        ZStack(alignment: .topLeading) {
            // Pins the stack's origin to the scene's, so the guides below are scene coordinates.
            Color.clear.frame(maxWidth: .infinity, maxHeight: .infinity)
            ForEach(boxes, id: \.id) { box in
                let centre = Double(box.anchor.x) / displayScale
                let top = Double(box.rect.top + box.rect.height) / displayScale + GooseSpacing.s4
                Text(box.id.shortLabel)
                    .gooseType(.coordinate, color: .contentSecondary)
                    .lineLimit(1)
                    .fixedSize()
                    // Labels name places in the scene, so they stop growing at xLarge instead of covering it.
                    .dynamicTypeSize(...DynamicTypeSize.xLarge)
                    .padding(.horizontal, GooseSpacing.s8)
                    .padding(.vertical, 2)
                    // A void pill halo, so a label reads cleanly over the pond's dotted rings (D55-R2 B9).
                    .background(theme.void.opacity(0.85), in: Capsule(style: .continuous))
                    // Centred under its own sprite, moved only by the overhang past the screen edge (its own width).
                    .alignmentGuide(.leading) { d in -min(max(centre - d.width / 2, edge), width - edge - d.width) }
                    .alignmentGuide(.top) { _ in -top }
            }
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

/// The baked terrain plus the lagoon bloom base. Never re-drawn by touches or the clock.
private struct PondTerrainLayer: View, Equatable {
    let image: CGImage
    let projection: PondSceneProjection

    @Environment(\.displayScale) private var displayScale

    nonisolated static func == (a: Self, b: Self) -> Bool { a.image === b.image && a.projection == b.projection }

    var body: some View {
        Canvas { context, _ in
            let s = Double(projection.scale) / displayScale
            context.draw(Image(decorative: image, scale: 1).interpolation(.none),
                         in: CGRect(x: 0, y: 0, width: Double(projection.columns) * s, height: Double(projection.rows) * s))
        }
        .allowsHitTesting(false)
    }
}

/// What the pond goose wears this tick (`effectivePondRenderPlan`): its loop, mount, and the props drawn over it.
struct PondGooseOutfit: Equatable, Sendable {
    let loop: CoreLoopId
    let mount: TwinProp?
    let propsAbove: [TwinProp]

    init(_ plan: TwinRenderPlan) {
        loop = plan.loop
        mount = plan.sockets[.mount].map(GooseTwinAtlasMapping.prop)
        propsAbove = GooseTwinAtlasMapping.propsAboveCharacter(state: plan.state, sockets: plan.sockets, eyeOverlay: plan.eyeOverlay)
    }
}

extension PondSceneProjection {
    /// The goose is the pond's hero, so it draws at 2.5x the Kotlin `gooseScale` (still a whole number of device pixels
    /// per texel, so the pixel art stays nearest-neighbour crisp); its hit box uses the same scale (D55 A13).
    var heroGooseScale: Int { max(Int((Double(gooseScale) * 2.5).rounded()), 1) }
}

/// Hit geometry of the live pond (`gooseRect`, `centeredSprite`, `buildLandmarkHitBoxes`), in device pixels.
enum PondLiveGeometry {
    /// The goose's sprite box: feet on its world point, 33 rows when swimming, lifted 4 texels mid-honk.
    static func gooseRect(_ p: PondSceneProjection, goose: PondScenePoint, world: PondWorldState?, offWrist: Bool) -> PondSceneRect {
        let anchor = p.project(goose.x, goose.y)
        let swimming = !offWrist && world?.isSwimming == true
        let foot = swimming ? 32 : 35
        let hop = !offWrist && world?.mode == .honkBurst ? 4 : 0
        let gs = p.heroGooseScale
        return PondSceneRect(left: Int(anchor.x) - 20 * gs, top: Int(anchor.y) - (foot + hop) * gs,
                             width: GooseTwinAtlasLut.charCellPx * gs, height: GoosePondWorldEngine.spriteSrcHeight(isSwimming: swimming) * gs)
    }

    @MainActor
    static func gooseRect(_ p: PondSceneProjection, model: GoosePondSceneModel) -> PondSceneRect {
        gooseRect(p, goose: model.goose, world: model.world, offWrist: model.plan?.state == .offWrist)
    }

    static func centered(_ p: PondSceneProjection, _ x: Float, _ y: Float, size: Int) -> PondSceneRect {
        PondSceneRect.centered(p.project(x, y), size: size * p.scale)
    }

    /// The visiting cameo (and a swan's companion frog), only when there are tiles to draw them.
    static func cameoRects(_ p: PondSceneProjection, world: PondWorldState?, hasTiles: Bool) -> [PondSceneRect] {
        guard hasTiles, let w = world else { return [] }
        switch w.cameoSpecies {
        case .none: return []
        case .lilypadFrog: return [centered(p, w.cameoX, w.cameoY, size: PondSpriteTile.lilypadFrog.sizePx)]
        case .perthBlackSwan:
            var out = [centered(p, w.cameoX, w.cameoY, size: PondSpriteTile.perthBlackSwan.sizePx)]
            if w.hasCompanionFrog { out.append(centered(p, w.companionFrogX, w.companionFrogY, size: PondSpriteTile.lilypadFrog.sizePx)) }
            return out
        }
    }

    /// Every landmark slot, unlocked or a survey stake, in `PondLandmarkId.allCases` order.
    static func landmarkBoxes(_ p: PondSceneProjection, _ landmarks: [PondLandmarkId: PondLandmarkStatus]) -> [PondLandmarkHitBox] {
        PondLandmarkId.allCases.map { id in
            let status = landmarks[id]
            let slot = status?.slot ?? id.defaultSlot
            let anchor = p.project(Float(slot.anchorX), Float(slot.anchorY))
            let size = status?.isUnlocked == true ? GoosePondAtlasLut.landmarkCellPx : PondSpriteTile.surveyStake.sizePx
            return PondLandmarkHitBox(id: id, anchor: anchor, rect: PondSceneRect.centered(anchor, size: size * p.scale))
        }
    }
}

/// The living pond: bloom, flora, fireflies, swim wakes, ripples, landmarks and dinghy, reticles, cameos, the goose
/// and the weather (`drawPondPlayClipped` order). Its clock runs only while the scene is active and motion is on.
struct PondLifeLayer: View {
    let model: GoosePondSceneModel
    let projection: PondSceneProjection
    let sprites: GooseTwinSpriteCache?
    let tiles: GoosePondTileCache?

    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.displayScale) private var displayScale
    @Environment(\.gooseTheme) private var theme
    @State private var epoch = Date()

    var body: some View {
        let ripples = model.ripples
        let state = PondLifeState(model)
        // Display rate only while a touch ripple ages. A host-stepped world redraws through Observation on each world
        // tick (fireflies and bloom follow `world.tick`); the keyhole goose without a world keeps a world-tick clock.
        let hasWorld = state.world != nil
        let isPaused = scenePhase != .active || reduceMotion || (ripples.isEmpty && hasWorld)
        let interval: Double? = ripples.isEmpty ? Double(GoosePondWorldEngine.worldTickPeriodMs) / 1000 : nil
        let scene = PondLifeScene(state: state, p: projection, sprites: sprites, tiles: tiles, theme: theme,
                                  rippleTint: model.rippleTint(theme.roles), reduceMotion: reduceMotion)
        TimelineView(.animation(minimumInterval: interval, paused: isPaused)) { context in
            let now = isPaused ? epoch : context.date
            Canvas { gc, size in
                gc.clip(to: Path(CGRect(x: 0, y: 0, width: Double(projection.playColumns * projection.scale) / displayScale,
                                        height: Double(projection.playRows * projection.scale) / displayScale)))
                scene.draw(gc, scale: displayScale, now: now, epoch: epoch, ripples: ripples)
            }
        }
        .allowsHitTesting(false)
        .task(id: ripples.last?.start) {
            // Expire ripples on their own clock, so a paused timeline (Reduce Motion, background) still clears them.
            try? await Task.sleep(for: .seconds(GoosePondSceneModel.rippleLifetime))
            model.pruneRipples()
        }
    }
}

/// Everything a pond frame reads from the model, captured in `body` so each field is tracked (a world tick, an unlock
/// or a weather change redraws even while the clock is paused).
private struct PondLifeState {
    let world: PondWorldState?
    let landmarks: [PondLandmarkId: PondLandmarkStatus]
    let outfit: PondGooseOutfit?
    let wakes: PondSwimWakeRing
    let weather: PondWeather
    let ecology: PondEcologyTier?
    let focusedLandmark: PondLandmarkId?
    let isNight: Bool
    let mono: Bool
    let goose: PondScenePoint
    let gooseAnim: TwinBaseAnim
    let offWrist: Bool

    @MainActor
    init(_ model: GoosePondSceneModel) {
        world = model.world
        landmarks = model.landmarks
        outfit = model.outfit
        wakes = model.wakes
        weather = model.weather
        ecology = model.ecology
        focusedLandmark = model.focusedLandmark
        isNight = model.isNight
        mono = model.mono
        goose = model.goose
        gooseAnim = model.gooseAnim
        offWrist = model.plan?.state == .offWrist
    }
}

/// One frame of the living pond, in device pixels from the projection, drawn in points.
@MainActor
private struct PondLifeScene {
    let state: PondLifeState
    let p: PondSceneProjection
    let sprites: GooseTwinSpriteCache?
    let tiles: GoosePondTileCache?
    let theme: GooseSwiftUITheme
    let rippleTint: RGBA8
    let reduceMotion: Bool

    func draw(_ gc: GraphicsContext, scale: Double, now: Date, epoch: Date, ripples: [PondRipple]) {
        let ink = PondInk(gc: gc, scale: scale, texel: Double(p.scale))
        let elapsed = now.timeIntervalSince(epoch)
        let world = state.world
        let localTick = reduceMotion ? 0 : world?.tick ?? Int(elapsed * 1000 / Double(GoosePondWorldEngine.worldTickPeriodMs))
        // World layers animate on the engine's tick; Reduce Motion holds every sprite on frame 0.
        let worldTick = reduceMotion ? 0 : (world?.tick ?? localTick)
        let tint = Color(goose: rippleTint)
        let mono = state.mono

        // Lagoon bloom (`drawBioluminescentLagoonBloom`).
        let bloom = PondMotion.lagoonBloomAlpha(tick: localTick, mono: mono, pureOled: theme.pureOled, reducedMotion: reduceMotion)
        if bloom > 0 {
            let c = p.project(GoosePondWorldEngine.coveCenterX, GoosePondWorldEngine.coveCenterY)
            ink.glow(c, radiusPx: max(52 * Double(p.scale), 1), tint.opacity(Double(bloom)))
        }
        if let tiles { drawFlora(ink, tiles, worldTick: worldTick) }
        if let world, let tiles, world.tapRippleTicksLeft > 0, let rx = world.tapRippleX, let ry = world.tapRippleY {
            ink.rippleRings(p.project(rx, ry), progress: PondMotion.rippleProgress(ticksLeft: world.tapRippleTicksLeft),
                            tint: tint, reduceMotion: reduceMotion, texel: Double(p.scale))
            ink.blit(tiles.rippleSprite(frame: GoosePondWorldEngine.tapRippleFrameIndex(world.tapRippleTicksLeft), tint: rippleTint),
                     PondLiveGeometry.centered(p, rx, ry, size: PondSpriteTile.tapWaterRipple.sizePx))
        }
        // Water effects (`drawPondWaterEffectsLayer`): fireflies, swim V-wakes, ripples.
        for i in 0..<PondMotion.fireflyCount {
            let at = p.project(PondMotion.fireflyX(i, tick: localTick, reducedMotion: reduceMotion),
                               PondMotion.fireflyY(i, tick: localTick, reducedMotion: reduceMotion))
            ink.texel(at, tint.opacity(Double(PondMotion.fireflyAlpha(i, tick: localTick, reducedMotion: reduceMotion))))
        }
        drawWakes(ink, tint)
        for ripple in ripples {
            let age = reduceMotion ? 0 : now.timeIntervalSince(ripple.start)
            let progress = Float(min(max(age / GoosePondSceneModel.rippleLifetime, 0), 1))
            guard progress < 1 else { continue }
            ink.rippleRings(p.project(ripple.worldX, ripple.worldY), progress: progress, tint: tint, reduceMotion: reduceMotion,
                            texel: Double(p.scale))
        }
        if let tiles {
            drawLandmarks(ink, tiles, worldTick: worldTick)
            drawReticles(ink, worldTick: worldTick)
            if let world { drawCameos(ink, tiles, world, worldTick: worldTick) }
        }
        drawGoose(ink, gc: gc, scale: scale, localTick: localTick, elapsed: elapsed, tint: tint)
        drawWeather(ink, tick: worldTick, tint: tint)
    }

    // MARK: Flora, landmarks, cameos

    /// `blitPondFloraAndRipples`: lotus pads (bloomed at high ecology) and swaying cattails.
    private func drawFlora(_ ink: PondInk, _ tiles: GoosePondTileCache, worldTick: Int) {
        guard let ecology = state.ecology else { return }
        for pad in GoosePondWorldEngine.activeLilypads(ecology) {
            let frame = pad.hasBloom && ecology == .high ? 1 : 0
            ink.blit(tiles.sprite(.lotusLilypad, frame: frame),
                     PondLiveGeometry.centered(p, Float(pad.x), Float(pad.y), size: PondSpriteTile.lotusLilypad.sizePx))
        }
        let reedFrame = ecology == .rest ? 0 : (worldTick >> 2) & 1
        for reed in GoosePondWorldEngine.activeReeds(ecology) {
            ink.blit(tiles.sprite(.cattailReeds, frame: reedFrame),
                     PondLiveGeometry.centered(p, Float(reed.x), Float(reed.y - 3), size: PondSpriteTile.cattailReeds.sizePx))
        }
    }

    /// `blitPondLandmarksAndDinghy`, in `PondLandmarkId.allCases` order: a light halo at night (always for the campfire
    /// and the greenhouse), the landmark at its tier, steam over the shack and a tier-2 sauna, a survey stake while
    /// locked; then the sailing dinghy once the pier is built.
    private func drawLandmarks(_ ink: PondInk, _ tiles: GoosePondTileCache, worldTick: Int) {
        let pulse = (worldTick >> 1) & 1
        for id in PondLandmarkId.allCases {
            let status = state.landmarks[id]
            let slot = status?.slot ?? id.defaultSlot
            let ax = Float(slot.anchorX), ay = Float(slot.anchorY)
            let tier = status?.tier ?? 0
            if tier >= 1 {
                if state.isNight || id == .cozyCampfire || id == .labGreenhouse {
                    ink.blit(tiles.sprite(.landmarkLightHalo, frame: pulse, role: id.accentRole),
                             PondLiveGeometry.centered(p, ax, ay, size: PondSpriteTile.landmarkLightHalo.sizePx))
                }
                ink.blit(tiles.landmark(id, tier: tier), PondLiveGeometry.centered(p, ax, ay, size: GoosePondAtlasLut.landmarkCellPx))
                if id == .espressoShack || (id == .cedarTrack && tier >= 2) {
                    ink.blit(tiles.sprite(.steamWisps, frame: pulse, role: .copperWarning),
                             PondLiveGeometry.centered(p, ax + 3, ay - 14, size: PondSpriteTile.steamWisps.sizePx))
                }
            } else {
                ink.blit(tiles.sprite(.surveyStake, frame: 0, role: .copperWarning),
                         PondLiveGeometry.centered(p, ax, ay, size: PondSpriteTile.surveyStake.sizePx))
            }
        }
        if state.landmarks[.sailingPier]?.isUnlocked == true, let world = state.world {
            ink.blitMirrored(tiles.sprite(.tackingPondDinghy, frame: pulse), p, world.dinghyX, world.dinghyY,
                             size: PondSpriteTile.tackingPondDinghy.sizePx, facing: world.dinghyDir)
        }
    }

    /// `drawLandmarkLeicaReticles`: survey ticks on locked (or nearby) slots, a split reticle on the focused one.
    private func drawReticles(_ ink: PondInk, worldTick: Int) {
        let graticule = theme.color(.borderGraticule)
        let lineNow = state.mono ? theme.color(.contentPrimary) : theme.color(.lineNow)
        let lock = state.mono ? theme.color(.contentPrimary) : Color(goose: rippleTint)
        for id in PondLandmarkId.allCases {
            let status = state.landmarks[id]
            let mode = PondReticle.mode(id, status: status, focused: state.focusedLandmark, near: state.world?.nearLandmark)
            guard mode != .none else { continue }
            let slot = status?.slot ?? id.defaultSlot
            let center = ink.point(p.project(Float(slot.anchorX), Float(slot.anchorY)))
            let alpha = Double(mode.alpha(tick: worldTick, reducedMotion: reduceMotion))
            let radius = max(Double(GoosePondAtlasLut.landmarkCellPx) * 0.62 * Double(p.scale) / ink.scale, 12)
            if mode == .focused {
                ink.focusedReticle(center, radius: radius, line: lineNow.opacity(alpha),
                                   accent: (status?.isUnlocked == true ? lock : graticule).opacity(alpha))
            } else {
                ink.surveyTicks(center, radius: radius * 0.78, color: graticule.opacity(alpha))
            }
        }
    }

    /// `blitPondCameoSprites`: a black swan (mirrored to its heading, maybe with a frog companion) or a lily-pad frog.
    private func drawCameos(_ ink: PondInk, _ tiles: GoosePondTileCache, _ w: PondWorldState, worldTick: Int) {
        switch w.cameoSpecies {
        case .none:
            break
        case .perthBlackSwan:
            ink.blitMirrored(tiles.sprite(.perthBlackSwan, frame: (worldTick >> 1) & 1), p, w.cameoX, w.cameoY,
                             size: PondSpriteTile.perthBlackSwan.sizePx, facing: w.cameoFacingDir)
            if w.hasCompanionFrog {
                ink.blit(tiles.sprite(.lilypadFrog, frame: (worldTick >> 2) & 1),
                         PondLiveGeometry.centered(p, w.companionFrogX, w.companionFrogY, size: PondSpriteTile.lilypadFrog.sizePx))
            }
        case .lilypadFrog:
            ink.blit(tiles.sprite(.lilypadFrog, frame: (worldTick >> 2) & 1),
                     PondLiveGeometry.centered(p, w.cameoX, w.cameoY, size: PondSpriteTile.lilypadFrog.sizePx))
        }
    }

    // MARK: Water, goose, weather

    /// `drawPondVWakeTrails`: two arms of three texels per wake, fading with age.
    private func drawWakes(_ ink: PondInk, _ tint: Color) {
        let wakes = state.wakes
        for i in 0..<PondSwimWakeRing.capacity where wakes.age[i] >= 0 {
            let alpha = PondSwimWakeRing.alpha(age: wakes.age[i], reducedMotion: reduceMotion)
            for step in 1...3 {
                let arms = wakes.arms(i, step: step)
                let c = tint.opacity(Double(alpha * (1.15 - Float(step) * 0.22)))
                ink.texel(p.project(arms.left.x, arms.left.y), c)
                ink.texel(p.project(arms.right.x, arms.right.y), c)
            }
        }
    }

    /// `blitPondCameosAndGoose`'s goose: swim ripple and cove FX, honk rings, then the sprite mirrored to its heading
    /// with its pond outfit. Without a world it stands at the keyhole on its own clock.
    private func drawGoose(_ ink: PondInk, gc: GraphicsContext, scale: Double, localTick: Int, elapsed: TimeInterval, tint: Color) {
        guard let sprites else { return }
        let bounds = PondLiveGeometry.gooseRect(p, goose: state.goose, world: state.world, offWrist: state.offWrist)
        let gs = Double(p.heroGooseScale)
        guard let world = state.world else {
            let anim = state.gooseAnim
            guard anim.isGoosePresent else { return }
            let fps = Double(anim.defaultFps)
            let frame = reduceMotion || fps <= 0 ? 0 : Int(elapsed * fps) % anim.frameCount
            ink.blit(sprites.frame(anim, frame), bounds)
            return
        }
        if state.offWrist {
            ink.blit(sprites.frame(.offWristSignpost, 0), bounds)
            return
        }
        if world.isSwimming {
            ink.rippleRings(p.project(world.gooseX, world.gooseY + 1), progress: PondMotion.rippleProgress(ticksLeft: 4), tint: tint,
                            reduceMotion: reduceMotion, texel: Double(p.scale))
            let fx = TwinAmbientFx.coveRipple
            ink.blit(sprites.ambientFx(fx, reduceMotion ? 0 : (world.tick >> 1) & 1, ripple: GoosePondTileCache.rippleTint(theme.roles, rippleTint)),
                     PondLiveGeometry.centered(p, world.gooseX, world.gooseY + 1, size: fx.sizePx))
        }
        if world.mode == .honkBurst && world.modeTicksRemaining > 0 {
            ink.rippleRings(p.project(world.gooseX, world.gooseY),
                            progress: PondMotion.rippleProgress(ticksLeft: world.modeTicksRemaining, maxTicks: GoosePondWorldEngine.honkBurstTicks),
                            tint: tint, reduceMotion: reduceMotion, texel: Double(p.scale))
        }
        let outfit = state.outfit
        let loop = outfit?.loop ?? world.activeLoop
        let anim: TwinBaseAnim = world.mode == .honkBurst ? .honkJump : loop == .honkJump ? .idlePerch : GooseTwinAtlasMapping.anim(loop)
        let frame = reduceMotion ? 0 : GoosePondWorldEngine.spriteFrameIndex(world, anim.frameCount)
        let word = GooseTwinAtlasLut.socketWord(anim, frame)
        var layer = gc
        layer.translateBy(x: Double(bounds.left) / scale, y: Double(bounds.top) / scale)
        if world.facingDir < 0 {
            layer.translateBy(x: 20 * gs / scale, y: 0)
            layer.scaleBy(x: -1, y: 1)
            layer.translateBy(x: -20 * gs / scale, y: 0)
        }
        let local = PondInk(gc: layer, scale: scale, texel: gs)
        func prop(_ prop: TwinProp) {
            let at = GooseTwinAtlasMapping.propOffset(prop, socketWord: word)
            local.blitScaled(sprites.prop(prop, frame % GooseTwinAtlasLut.propFrameCount(prop)), x: at.x, y: at.y,
                             w: GooseTwinAtlasLut.propSizePx(prop), h: GooseTwinAtlasLut.propSizePx(prop))
        }
        if let mount = outfit?.mount { prop(mount) }
        let rows = GoosePondWorldEngine.spriteSrcHeight(isSwimming: world.isSwimming)
        local.blitScaled(sprites.frame(anim, frame, rows: rows), x: 0, y: 0, w: GooseTwinAtlasLut.charCellPx, h: rows)
        for each in outfit?.propsAbove ?? [] { prop(each) }
    }

    /// `drawPondWeather`: breeze streaks or slanted rain over the play area, rain splashing on water. A frozen tick
    /// (Reduce Motion) leaves one calm still frame.
    private func drawWeather(_ ink: PondInk, tick: Int, tint: Color) {
        let weather = state.weather
        let count = PondWeatherLayout.dropCount(weather)
        guard count > 0 else { return }
        let primary = theme.color(.contentPrimary)
        let streak = primary.opacity(PondWeatherLayout.inkAlpha(weather))
        let splash = (state.mono ? primary : tint).opacity(PondWeatherLayout.splashAlpha)
        let p = self.p
        for i in 0..<count {
            let drop = PondWeatherLayout.drop(i, weather: weather, tick: tick, playColumns: p.playColumns, playRows: p.playRows) { c, r in
                GoosePondBackdropRaster.signedDepthAt(p, c, r) > 0
            }
            for step in 0...2 { ink.cell(drop.column + step * drop.slant.dx, drop.row + step * drop.slant.dy, streak) }
            if drop.splashes { ink.cell(drop.column - 1, drop.row + 1, splash, width: 3) }
        }
    }
}

/// Device-pixel drawing for the pond (projection space), converted to points once per call.
private struct PondInk {
    let gc: GraphicsContext
    let scale: Double
    /// Device pixels per world texel (`projection.scale`, or `gooseScale` inside the goose transform).
    let texel: Double

    func point(_ p: PondScenePoint) -> CGPoint { CGPoint(x: Double(p.x) / scale, y: Double(p.y) / scale) }

    func texel(_ at: PondScenePoint, _ color: Color) {
        gc.fill(Path(CGRect(x: Double(at.x) / scale, y: Double(at.y) / scale, width: texel / scale, height: texel / scale)),
                with: .color(color))
    }

    /// A raster cell (column, row) of the projection grid.
    func cell(_ column: Int, _ row: Int, _ color: Color, width: Int = 1) {
        let t = texel / scale
        gc.fill(Path(CGRect(x: Double(column) * t, y: Double(row) * t, width: Double(width) * t, height: t)), with: .color(color))
    }

    func rect(_ r: PondSceneRect) -> CGRect {
        CGRect(x: Double(r.left) / scale, y: Double(r.top) / scale, width: Double(r.width) / scale, height: Double(r.height) / scale)
    }

    func blit(_ image: CGImage?, _ r: PondSceneRect) {
        guard let image else { return }
        gc.draw(Image(decorative: image, scale: 1).interpolation(.none), in: rect(r))
    }

    /// `blitMirroredWorldSprite`: flipped about its centre when heading west.
    func blitMirrored(_ image: CGImage?, _ p: PondSceneProjection, _ x: Float, _ y: Float, size: Int, facing: Int) {
        guard let image, x.isFinite, y.isFinite else { return }
        let r = PondLiveGeometry.centered(p, x, y, size: size)
        guard facing < 0 else { return blit(image, r) }
        let c = point(p.project(x, y))
        var flipped = gc
        flipped.translateBy(x: c.x, y: 0)
        flipped.scaleBy(x: -1, y: 1)
        flipped.translateBy(x: -c.x, y: 0)
        flipped.draw(Image(decorative: image, scale: 1).interpolation(.none), in: rect(r))
    }

    /// `blitScaledQuad`: logical texels at `texel` device pixels each, rounded to whole pixels.
    func blitScaled(_ image: CGImage?, x: Int, y: Int, w: Int, h: Int) {
        guard let image else { return }
        let x0 = (Double(x) * texel).rounded(), y0 = (Double(y) * texel).rounded()
        let x1 = (Double(x + w) * texel).rounded(), y1 = (Double(y + h) * texel).rounded()
        gc.draw(Image(decorative: image, scale: 1).interpolation(.none),
                in: CGRect(x: x0 / scale, y: y0 / scale, width: max(x1 - x0, 1) / scale, height: max(y1 - y0, 1) / scale))
    }

    func glow(_ center: PondScenePoint, radiusPx: Double, _ color: Color) {
        let c = point(center), r = radiusPx / scale
        gc.fill(Path(ellipseIn: CGRect(x: c.x - r, y: c.y - r, width: r * 2, height: r * 2)),
                with: .radialGradient(Gradient(colors: [color, color.opacity(0)]), center: c, startRadius: 0, endRadius: r))
    }

    /// `drawBioluminescentRippleRings`: a soft glow and two hairline rings that widen and fade with progress.
    func rippleRings(_ center: PondScenePoint, progress: Float, tint: Color, reduceMotion: Bool, texel worldTexel: Double) {
        guard center.x.isFinite, center.y.isFinite else { return }
        let alpha = Double(PondMotion.rippleAlpha(progress, reducedMotion: reduceMotion))
        let c = point(center)
        let base = (10 + 16 * Double(progress)) * worldTexel / scale
        let glowR = max(base * 1.4, 1 / scale)
        gc.fill(Path(ellipseIn: CGRect(x: c.x - glowR, y: c.y - glowR, width: glowR * 2, height: glowR * 2)),
                with: .radialGradient(Gradient(colors: [tint.opacity(alpha * 0.28), tint.opacity(0)]), center: c, startRadius: 0,
                                      endRadius: glowR))
        for (radius, a) in [(base, alpha), (base * 0.58, alpha * 0.55)] {
            gc.stroke(Path(ellipseIn: CGRect(x: c.x - radius, y: c.y - radius, width: radius * 2, height: radius * 2)),
                      with: .color(tint.opacity(a)), lineWidth: 0.5)
        }
    }

    func line(_ a: CGPoint, _ b: CGPoint, _ color: Color) {
        var path = Path()
        path.move(to: a)
        path.addLine(to: b)
        gc.stroke(path, with: .color(color), lineWidth: 0.5)
    }

    /// `drawFocusedLeicaReticle`.
    func focusedReticle(_ c: CGPoint, radius: Double, line lineColor: Color, accent: Color) {
        let inner = radius - 3, outer = radius + 5, gap = 3.0, split = 6.0
        gc.stroke(Path(ellipseIn: CGRect(x: c.x - radius, y: c.y - radius, width: radius * 2, height: radius * 2)),
                  with: .color(accent), lineWidth: 0.5)
        line(CGPoint(x: c.x, y: c.y - outer), CGPoint(x: c.x, y: c.y - inner), lineColor)
        line(CGPoint(x: c.x, y: c.y + inner), CGPoint(x: c.x, y: c.y + outer), lineColor)
        line(CGPoint(x: c.x - outer, y: c.y), CGPoint(x: c.x - inner, y: c.y), lineColor)
        line(CGPoint(x: c.x + inner, y: c.y), CGPoint(x: c.x + outer, y: c.y), lineColor)
        line(CGPoint(x: c.x - split, y: c.y), CGPoint(x: c.x - gap, y: c.y), accent)
        line(CGPoint(x: c.x + gap, y: c.y), CGPoint(x: c.x + split, y: c.y), accent)
    }

    /// `drawSurveyLeicaTicks`: four 3-pt ticks just outside `radius`.
    func surveyTicks(_ c: CGPoint, radius: Double, color: Color) {
        let arm = 3.0
        line(CGPoint(x: c.x, y: c.y - radius - arm), CGPoint(x: c.x, y: c.y - radius), color)
        line(CGPoint(x: c.x, y: c.y + radius), CGPoint(x: c.x, y: c.y + radius + arm), color)
        line(CGPoint(x: c.x - radius - arm, y: c.y), CGPoint(x: c.x - radius, y: c.y), color)
        line(CGPoint(x: c.x + radius, y: c.y), CGPoint(x: c.x + radius + arm, y: c.y), color)
    }
}

/// The pure motion curves of GoosePondScene.kt:75-238.
enum PondMotion {
    static let fireflyCount = 8
    private static let anchorX: [Float] = [52, 136, 67, 56, 139, 124, 46, 144]
    private static let anchorY: [Float] = [54, 55, 86, 58, 60, 85, 68, 70]

    static func lagoonBloomAlpha(tick: Int, mono: Bool, pureOled: Bool, reducedMotion: Bool) -> Float {
        if pureOled { return 0 }
        let base: Float = mono ? 0.035 : 0.085
        return reducedMotion ? base : base * (0.85 + 0.15 * cos(Float(tick) * 0.18))
    }

    static func fireflyX(_ index: Int, tick: Int, reducedMotion: Bool) -> Float {
        let i = ((index % fireflyCount) + fireflyCount) % fireflyCount
        if reducedMotion { return anchorX[i] }
        let phase = Float(tick) * 0.22 + Float(i) * 1.15
        return min(max(anchorX[i] + cos(phase) * 2.4, 14), 178)
    }

    static func fireflyY(_ index: Int, tick: Int, reducedMotion: Bool) -> Float {
        let i = ((index % fireflyCount) + fireflyCount) % fireflyCount
        if reducedMotion { return anchorY[i] }
        let phase = Float(tick) * 0.22 + Float(i) * 1.15
        return min(max(anchorY[i] + sin(phase * 0.78 + Float(i) * 0.6) * 1.6, 36), 108)
    }

    static func fireflyAlpha(_ index: Int, tick: Int, reducedMotion: Bool) -> Float {
        if reducedMotion { return 0.45 }
        let i = ((index % fireflyCount) + fireflyCount) % fireflyCount
        return min(max(0.48 + 0.30 * sin(Float(tick) * 0.30 + Float(i) * 0.9), 0.18), 0.82)
    }

    /// `pondRippleProgress`: 0 when a ripple is born, 1 when its ticks run out.
    static func rippleProgress(ticksLeft: Int, maxTicks: Int = GoosePondWorldEngine.tapRippleTicks) -> Float {
        let safeMax = max(maxTicks, 1)
        let clamped = min(max(ticksLeft, 0), safeMax)
        return min(max(Float(safeMax - clamped) / Float(safeMax), 0), 1)
    }

    /// `pondRippleAlpha`.
    static func rippleAlpha(_ progress: Float, reducedMotion: Bool) -> Float {
        let p = min(max(progress, 0), 1)
        return reducedMotion ? 0.45 : min(max(0.85 * (1 - 0.75 * p), 0.15), 0.85)
    }
}
