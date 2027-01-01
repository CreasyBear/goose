import CoreGraphics
import Foundation
import GooseAppState
import GooseBiohack

// The Pocket Pond's living-world layers (GoosePondScene.kt + the effect rings of GoosePondWorldOverlay.kt): weather,
// the swim V-wake ring buffer, landmark reticles and the pre-tinted pond tile sprites. Pure values plus one cache.

/// `PondWeather` (GoosePondScene.kt:73). The pond's weather toggle cycles Still -> Breeze -> Rain.
enum PondWeather: Int, CaseIterable, Sendable {
    case still, breeze, rain

    var next: PondWeather { PondWeather(rawValue: (rawValue + 1) % Self.allCases.count) ?? .still }
}

/// `drawPondWeather`: deterministic streaks over the play area, so a frozen tick draws one calm, fixed frame.
enum PondWeatherLayout {
    struct Drop: Equatable, Sendable {
        let column: Int
        let row: Int
        /// The three texels of the streak, as (dx, dy) cell steps from the head.
        let slant: (dx: Int, dy: Int)
        /// A rain splash under the streak (only on water, every fourth tick per drop).
        let splashes: Bool

        static func == (a: Drop, b: Drop) -> Bool {
            a.column == b.column && a.row == b.row && a.slant == b.slant && a.splashes == b.splashes
        }
    }

    static func dropCount(_ weather: PondWeather) -> Int {
        switch weather {
        case .still: 0
        case .breeze: 12
        case .rain: 32
        }
    }

    /// Streak alpha: rain 0.38, breeze 0.24 (of content primary); the splash is 0.55 of the ripple tint.
    static func inkAlpha(_ weather: PondWeather) -> Double { weather == .rain ? 0.38 : 0.24 }
    static let splashAlpha = 0.55

    /// Drop `i` at world tick `tick`: rain falls diagonally, a breeze drifts sideways.
    static func drop(_ i: Int, weather: PondWeather, tick: Int, playColumns: Int, playRows: Int,
                     isWater: (Int, Int) -> Bool) -> Drop {
        let rain = weather == .rain
        let column = floorMod(i * 73 + tick * (rain ? 2 : 5), max(playColumns, 1))
        let row = floorMod(i * 47 + (rain ? tick * 7 : 0), max(playRows, 1))
        let splashes = rain && floorMod(tick + i, 4) == 0 && isWater(column, row)
        return Drop(column: column, row: row, slant: rain ? (-1, 1) : (1, 0), splashes: splashes)
    }

    static func floorMod(_ a: Int, _ n: Int) -> Int { ((a % n) + n) % n }
}

/// The goose's swim V-wake (`POND_WAKE_CAPACITY` 14, `POND_WAKE_MAX_AGE_TICKS` 10): fixed arrays, a moving head,
/// one slot per world tick of swimming, aged once per tick. Never grows.
struct PondSwimWakeRing: Equatable, Sendable {
    static let capacity = 14
    static let maxAgeTicks = 10
    /// `recordSwimWakeIfMoved`: at least this far in world units per tick.
    static let minStep: Float = 0.35

    private(set) var x = [Float](repeating: 0, count: capacity)
    private(set) var y = [Float](repeating: 0, count: capacity)
    private(set) var heading = [Float](repeating: 0, count: capacity)
    /// `-1` is an empty slot.
    private(set) var age = [Int](repeating: -1, count: capacity)
    private var head = 0

    var activeCount: Int { age.reduce(0) { $0 + ($1 >= 0 ? 1 : 0) } }

    /// One world tick: age every wake, then lay a new one if the goose swam far enough.
    mutating func step(from prevX: Float, _ prevY: Float, to state: PondWorldState) {
        for i in 0..<Self.capacity where age[i] >= 0 { age[i] = age[i] + 1 > Self.maxAgeTicks ? -1 : age[i] + 1 }
        let dx = state.gooseX - prevX, dy = state.gooseY - prevY
        guard state.isSwimming, (dx * dx + dy * dy).squareRoot() >= Self.minStep else { return }
        x[head] = state.gooseX
        y[head] = state.gooseY
        heading[head] = atan2(dy, dx)
        age[head] = 0
        head = (head + 1) % Self.capacity
    }

    mutating func clear() {
        for i in 0..<Self.capacity { age[i] = -1 }
    }

    /// `drawPondVWakeTrails` alpha.
    static func alpha(age: Int, reducedMotion: Bool) -> Float {
        reducedMotion ? 0.30 : min(max(0.68 * (1 - Float(age) / (Float(maxAgeTicks) + 1)), 0.10), 0.68)
    }

    /// The two arms of wake `i`, step `1...3`, in world units (clamped to the pond like Kotlin).
    func arms(_ i: Int, step: Int) -> (left: PondScenePoint, right: PondScenePoint) {
        let a = Float(age[i])
        let d = 1.6 + a * 0.45 + Float(step) * 1.25
        let left = Double(heading[i]) + Double.pi - 0.54, right = Double(heading[i]) + Double.pi + 0.54
        func at(_ angle: Double) -> PondScenePoint {
            PondScenePoint(min(max(x[i] + Float(cos(angle)) * d, 4), 188), min(max(y[i] + Float(sin(angle)) * d, 32), 116))
        }
        return (at(left), at(right))
    }
}

/// `PondReticleMode` + `resolveLandmarkReticleMode` + `pondReticleAlpha`.
enum PondReticle: Equatable, Sendable {
    case none, surveyLocked, focused

    static func mode(_ landmark: PondLandmarkId, status: PondLandmarkStatus?, focused: PondLandmarkId?,
                     near: PondLandmarkId?) -> PondReticle {
        if landmark == focused { return .focused }
        if status?.isUnlocked != true || landmark == near { return .surveyLocked }
        return .none
    }

    func alpha(tick: Int, reducedMotion: Bool) -> Float {
        switch self {
        case .none: 0
        case .surveyLocked: reducedMotion ? 0.65 : 0.58 + 0.12 * cos(Float(tick) * 0.25)
        case .focused: reducedMotion ? 0.95 : 0.82 + 0.16 * cos(Float(tick) * 0.35)
        }
    }
}

/// `goose_pond_tiles.png` cut and pre-tinted once per role (`preTintRoleAtlases`), plus the ripple-tinted tap tile.
@MainActor
final class GoosePondTileCache {
    let tiles: ArgbPixels
    let roles: GooseColorRoles
    let mono: Bool
    private var images: [Int: CGImage] = [:]
    private var rippleImages: [Int: CGImage] = [:]
    private var rippleTintKey: RGBA8?

    init(tiles: ArgbPixels, roles: GooseColorRoles, mono: Bool = false) {
        self.tiles = tiles
        self.roles = roles
        self.mono = mono
    }

    private func tint(_ role: TwinSignalRole) -> (r: RGBA8, g: RGBA8, b: RGBA8) {
        (roles.surfaceInstrument, roles.contentPrimary, mono ? roles.contentPrimary : GooseTwinSpriteCache.signal(role, roles))
    }

    /// `buildBioluminescentRippleFilter`: void / primary-to-tint 72% / tint.
    static func rippleTint(_ roles: GooseColorRoles, _ tint: RGBA8) -> (r: RGBA8, g: RGBA8, b: RGBA8) {
        let mid = GooseRaster.lerpArgb(roles.contentPrimary, tint, 0.72)
        return (roles.surfaceVoid, RGBA8(argb: mid), tint)
    }

    private func image(_ key: Int, x: Int, y: Int, size: Int, tint t: (r: RGBA8, g: RGBA8, b: RGBA8)) -> CGImage? {
        if let hit = images[key] { return hit }
        guard let image = cut(x: x, y: y, size: size, tint: t) else { return nil }
        images[key] = image
        return image
    }

    private func cut(x: Int, y: Int, size: Int, tint t: (r: RGBA8, g: RGBA8, b: RGBA8)) -> CGImage? {
        tiles.crop(x: x, y: y, width: size, height: size).flatMap { GooseRaster.makeImage(GooseRaster.preTint($0, r: t.r, g: t.g, b: t.b)) }
    }

    private static func roleIndex(_ role: TwinSignalRole) -> Int { TwinSignalRole.allCases.firstIndex(of: role) ?? 0 }

    /// A landmark at `tier` (1...3) in the landmark's accent role.
    func landmark(_ id: PondLandmarkId, tier: Int) -> CGImage? {
        let t = min(max(tier, 1), 3)
        let key = 1 << 20 | (PondLandmarkId.allCases.firstIndex(of: id) ?? 0) << 4 | t
        return image(key, x: GoosePondAtlasLut.landmarkSrcX(id.tile, t), y: GoosePondAtlasLut.landmarkSrcY(id.tile, t),
                     size: GoosePondAtlasLut.landmarkCellPx, tint: tint(id.accentRole))
    }

    /// A sprite tile frame tinted in `role` (default: the tile's own signal role).
    func sprite(_ tile: PondSpriteTile, frame: Int, role: TwinSignalRole? = nil) -> CGImage? {
        let r = role ?? tile.signalRole
        let f = GooseTwinAtlasLut.normalizeFrame(frame, tile.frameCount)
        let key = 2 << 20 | (PondSpriteTile.allCases.firstIndex(of: tile) ?? 0) << 8 | Self.roleIndex(r) << 4 | f
        return image(key, x: GoosePondAtlasLut.spriteSrcX(tile, f), y: tile.atlasY, size: tile.sizePx, tint: tint(r))
    }

    /// The tap ripple tile through the ripple filter. A new physiology tint drops the old cuts.
    func rippleSprite(frame: Int, tint rippleTint: RGBA8) -> CGImage? {
        if rippleTintKey != rippleTint {
            rippleImages.removeAll()
            rippleTintKey = rippleTint
        }
        let tile = PondSpriteTile.tapWaterRipple
        let f = GooseTwinAtlasLut.normalizeFrame(frame, tile.frameCount)
        if let hit = rippleImages[f] { return hit }
        guard let image = cut(x: GoosePondAtlasLut.spriteSrcX(tile, f), y: tile.atlasY, size: tile.sizePx,
                              tint: Self.rippleTint(roles, rippleTint)) else { return nil }
        rippleImages[f] = image
        return image
    }
}

extension RGBA8 {
    /// From an ARGB pixel (`GooseRaster` maths back into a palette value).
    init(argb: UInt32) {
        self.init((argb << 8) | (argb >> 24))
    }
}
