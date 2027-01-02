import CoreGraphics
import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI
import Testing
@testable import GooseiOS

/// The Design layer: Kotlin's rounding, tokens reach SwiftUI unchanged, the rasters and atlases, and the instrument maths.
/// (The Metal field and its packing were deleted in Round 6 with the field build: no screen drew them.)
@MainActor
struct FieldShaderContractTests {
    /// JVM `Math.round(float)` parity for `kotlinRound`, which the interferometer and the twin's dial use.
    @Test func kotlinRoundingMatchesTheJvm() {
        #expect(kotlinRound(0.49999997) == 0) // Float `x + 0.5` would round up to 1.0
        #expect(kotlinRound(0.5) == 1)
        #expect(kotlinRound(-0.5) == 0)
        #expect(kotlinRound(2.5) == 3)
        #expect(kotlinRound(.infinity) == Int(Int32.max))
    }

    // MARK: Repository files


    private func repoURL(_ relative: String) throws -> URL { try RepoFiles.url(relative) }

    private func repoFile(_ relative: String) throws -> String { try String(contentsOf: repoURL(relative), encoding: .utf8) }

    private func repoData(_ relative: String) throws -> Data { try Data(contentsOf: repoURL(relative)) }

    @Test func monumentClampsAtTokenScale() {
        #expect(GooseTypeLimits.monumentMaxFontScale == 1.15)
        #expect(abs(GooseFonts.clampedMonumentSize(scaledSize: 84 * 2.4, baseSize: 84) - 84 * 1.15) < 1e-9)
        #expect(abs(GooseFonts.clampedMonumentSize(scaledSize: 84 * 1.1, baseSize: 84) - 84 * 1.1) < 1e-9)
        #expect(GooseFonts.maxDynamicTypeSize == .accessibility3)
    }

    @Test func motionSnapsUnderReduceMotion() {
        #expect(GooseMotion.animation(GooseMotionTokens.settle, reduceMotion: true) == nil)
        #expect(GooseMotion.animation(GooseMotionTokens.press, reduceMotion: false) != nil)
    }

    // MARK: Rasters

    @Test func syntheticAtlasRastersToCGImage() throws {
        // A 480 x 336 synthetic atlas with one 2 x 2 basis-green block inside the idle-perch frame-0 cell.
        let w = GooseTwinAtlasLut.atlasWidth, h = GooseTwinAtlasLut.atlasHeight
        var px = [UInt32](repeating: 0, count: w * h)
        let x0 = GooseTwinAtlasLut.animSrcX(.idlePerch, 0) + 10, y0 = GooseTwinAtlasLut.animSrcY(.idlePerch, 0) + 10
        for dy in 0..<2 { for dx in 0..<2 { px[(y0 + dy) * w + x0 + dx] = 0xFF00_FF00 } }
        let atlas = ArgbPixels(width: w, height: h, pixels: px)
        #expect(GooseRaster.makeImage(atlas) != nil)

        let cell = try #require(atlas.crop(x: x0 - 10, y: y0 - 10, width: 40, height: 40))
        let rim = GooseRaster.dilateAlphaMask4Neighbor(cell)
        #expect(rim.width == 42 && rim.height == 42)
        #expect(rim.pixels.filter { $0 != 0 }.count == 12) // the 2x2 block plus its 4-neighbour ring
        #expect(rim[10, 10] == 0) // diagonal corner stays clear
        #expect(GooseRaster.makeImage(rim) != nil)

        let roles = GooseColorRoles.dark
        let tinted = GooseRaster.preTint(cell, r: roles.surfaceInstrument, g: roles.contentPrimary, b: roles.signalWarning)
        let p = tinted[10, 10]
        #expect(p >> 24 == 0xFF)
        #expect(UInt8((p >> 16) & 0xFF) == roles.contentPrimary.red)
        #expect(UInt8(p & 0xFF) == roles.contentPrimary.blue)

        let image = try #require(GooseRaster.makeImage(tinted))
        #expect(image.width == 40)
        #expect(!image.shouldInterpolate)

        let cache = GooseTwinSpriteCache(atlas: atlas, roles: roles)
        #expect(cache.frame(.idlePerch, 0) != nil)
        #expect(cache.rim(.idlePerch, 4) != nil) // frame index wraps like Kotlin `normalizeFrame`
    }

    /// ARGB in, premultiplied RGBA out: draws the image into a big-endian RGBA8 context and reads the bytes back.
    @Test func makeImageByteOrderAndPremultiplication() throws {
        let src = ArgbPixels(width: 6, height: 1, pixels: [0xFFFF_0000, 0xFF00_FF00, 0xFF00_00FF, 0x80FF_0000, 0, 0xFF12_3456])
        let image = try #require(GooseRaster.makeImage(src))
        var bytes = [UInt8](repeating: 0xEE, count: 6 * 4)
        let space = try #require(CGColorSpace(name: CGColorSpace.sRGB))
        let info = CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
        try bytes.withUnsafeMutableBytes { buf in
            let ctx = try #require(CGContext(data: buf.baseAddress, width: 6, height: 1, bitsPerComponent: 8, bytesPerRow: 24,
                                             space: space, bitmapInfo: info))
            ctx.clear(CGRect(x: 0, y: 0, width: 6, height: 1))
            ctx.setBlendMode(.copy)
            ctx.draw(image, in: CGRect(x: 0, y: 0, width: 6, height: 1))
        }
        let want: [[UInt8]] = [[255, 0, 0, 255], [0, 255, 0, 255], [0, 0, 255, 255], [128, 0, 0, 128], [0, 0, 0, 0],
                               [0x12, 0x34, 0x56, 255]]
        for i in 0..<6 { #expect(Array(bytes[i * 4..<i * 4 + 4]) == want[i], "pixel \(i)") }
    }

    @Test func pondTerrainBakeStopsWhenCancelled() async {
        let key = PondTerrainBake.Key(width: 1179, height: 2556, night: false, mono: false, pureOled: false,
                                      tint: GooseColorRoles.dark.signalLabActive)
        let result = await Task.detached { () -> PondTerrainBake? in
            withUnsafeCurrentTask { $0?.cancel() }
            return PondTerrainBake.bake(key, roles: .dark)
        }.value
        #expect(result == nil)
    }

    /// Cancelled while it runs (not before it starts): the `withTaskCancellationHandler` forwarding plus the per-row
    /// checks stop a large bake well before it would finish. Driven off the main actor so parallel suites do not
    /// delay the cancel; an attempt whose bake finished before the cancel landed is retried, never counted.
    @Test func pondTerrainBakeStopsWhenCancelledMidFlight() async throws {
        let key = PondTerrainBake.Key(width: 2048, height: 2732, night: true, mono: false, pureOled: false,
                                      tint: GooseColorRoles.dark.signalLabActive)
        let outcome = await Task.detached { () -> (stopped: PondTerrainBake??, latency: Duration, full: Duration) in
            let clock = ContinuousClock()
            // The fastest of three warm bakes: the time the cancelled bake would otherwise need.
            let full = (0..<3).map { _ in clock.measure { _ = PondTerrainBake.bake(key, roles: .dark) } }.min() ?? .zero
            for _ in 0..<5 {
                let started = TestFlag(), finished = TestFlag()
                let parent = Task { () -> PondTerrainBake? in
                    let work = Task.detached(priority: .userInitiated) { () -> PondTerrainBake? in
                        started.set()
                        defer { finished.set() }
                        return PondTerrainBake.bake(key, roles: .dark)
                    }
                    return await withTaskCancellationHandler { await work.value } onCancel: { work.cancel() }
                }
                while !started.isSet { try? await Task.sleep(for: .microseconds(100)) }
                try? await Task.sleep(for: full / 10)
                let cancelledAt = clock.now
                let inFlight = !finished.isSet
                parent.cancel()
                let result = await parent.value
                if inFlight { return (.some(result), clock.now - cancelledAt, full) }
            }
            return (.none, .zero, full)
        }.value
        let result = try #require(outcome.stopped, "every attempt finished before its cancel (full bake \(outcome.full))")
        #expect(result == nil, "a full bake takes \(outcome.full)")
        #expect(outcome.latency < outcome.full / 2, "stopped \(outcome.latency) after cancel; a full bake takes \(outcome.full)")
    }

    @Test func pondTerrainBakes() throws {
        let key = PondTerrainBake.Key(width: 1179, height: 2556, night: true, mono: false, pureOled: false,
                                      tint: GooseColorRoles.dark.signalLabActive)
        let bake = try #require(PondTerrainBake.bake(key, roles: .dark))
        #expect(bake.pixels.pixels.count == bake.projection.columns * bake.projection.rows)
        #expect(bake.pixels.pixels.contains { $0 != 0 })
        #expect(GooseRaster.makeImage(bake.pixels) != nil)
        let empty = PondTerrainBake.Key(width: 0, height: 10, night: false, mono: false, pureOled: false,
                                        tint: GooseColorRoles.dark.signalLabActive)
        #expect(PondTerrainBake.bake(empty, roles: .dark) == nil)
    }

    // MARK: Bundled atlases

    @Test func bundledAtlasesAreByteIdenticalToAndroid() throws {
        for name in ["goose_twin_atlas", "goose_pond_tiles"] {
            let ios = try repoData("ios/GooseiOS/Resources/Twin/\(name).png")
            let android = try repoData("android/app/src/main/res/drawable-nodpi/\(name).png")
            #expect(!ios.isEmpty && ios == android, "\(name)")
        }
        let yml = try repoFile("ios/GooseiOS.yml")
        #expect(yml.contains("      - path: GooseiOS/Resources/Twin\n        type: folder\n        buildPhase: resources\n"))
    }

    @Test func atlasPngDecodesToExactLutPixels() throws {
        let twin = try #require(GooseRaster.loadAtlasPng(url: try repoURL("ios/GooseiOS/Resources/Twin/goose_twin_atlas.png")))
        #expect(twin.width == GooseTwinAtlasLut.atlasWidth && twin.height == GooseTwinAtlasLut.atlasHeight)
        // The atlas is a 2-bit palette: transparent plus the pure R, G and B basis, kept exact (no colour management).
        #expect(Set(twin.pixels) == [0, 0xFFFF_0000, 0xFF00_FF00, 0xFF00_00FF])
        let idle = try #require(twin.crop(x: GooseTwinAtlasLut.animSrcX(.idlePerch, 0), y: GooseTwinAtlasLut.animSrcY(.idlePerch, 0),
                                          width: 40, height: 40))
        #expect(idle.pixels.contains { $0 >> 24 != 0 })
        for prop in [TwinProp.captainsHat, .mokaEspressoPot, .sleepZzzAura] {
            let side = GooseTwinAtlasLut.propSizePx(prop)
            let cell = try #require(twin.crop(x: GooseTwinAtlasLut.propSrcX(prop, 0), y: GooseTwinAtlasLut.propSrcY(prop), width: side, height: side))
            #expect(cell.pixels.contains { $0 >> 24 != 0 }, "\(prop)")
        }
        let pond = try #require(GooseRaster.loadAtlasPng(url: try repoURL("ios/GooseiOS/Resources/Twin/goose_pond_tiles.png")))
        #expect(pond.width == GoosePondAtlasLut.pondAtlasWidth && pond.height == GoosePondAtlasLut.pondAtlasHeight)
        let shack = try #require(pond.crop(x: GoosePondAtlasLut.landmarkSrcX(.espressoShack, 1), y: GoosePondAtlasLut.landmarkSrcY(.espressoShack, 1),
                                           width: 24, height: 24))
        #expect(shack.pixels.contains { $0 >> 24 != 0 })
        #expect(GooseRaster.loadAtlasPng(url: URL(fileURLWithPath: "/nonexistent/atlas.png")) == nil)
    }

    @Test func bundledAtlasLoaderReadsOffMain() async throws {
        let dir = try repoURL("ios/GooseiOS/Resources")
        let bundle = try #require(Bundle(path: dir.path))
        let atlas = try #require(await GooseRaster.loadBundledAtlas(.twin, bundle: bundle))
        #expect(atlas.width == GooseTwinAtlasLut.atlasWidth)
        let tiles = try #require(await GooseRaster.loadBundledAtlas(.pondTiles, bundle: bundle))
        #expect(tiles.height == GoosePondAtlasLut.pondAtlasHeight)
    }

    /// Premultiplied stored bytes come back straight, rounded (`argbPixels`).
    @Test func argbDecodeUndoesPremultiplication() throws {
        let src = ArgbPixels(width: 4, height: 1, pixels: [0x80FF_0000, 0xFF12_3456, 0, 0x4000_FF00])
        let image = try #require(GooseRaster.makeImage(src))
        let back = try #require(GooseRaster.argbPixels(image))
        #expect(back.pixels == [0x80FF_0000, 0xFF12_3456, 0, 0x4000_FF00])
    }

    // MARK: Instrument maths

    @Test func thermalFluxMathMatchesKotlin() {
        #expect(ThermalFluxMath.equilibriumRatio(intake: 1800, burn: 2200).inPct == 45)
        #expect(ThermalFluxMath.equilibriumRatio(intake: 0, burn: 0).inPct == 50)
        #expect(ThermalFluxMath.scaleMaxKcal(intake: 2150, burn: 1900) == 2200)
        #expect(ThermalFluxMath.scaleMaxKcal(intake: 0, burn: 0) == 2000)
        #expect(ThermalFluxMath.scaleMaxKcal(intake: 350, burn: 10) == 400)
        #expect(ThermalFluxMath.scaleMaxKcal(intake: 3100, burn: 0) == 3500)
        let intake = ThermalFluxMath.intakeCurve(total: 1500, series: [FluxPoint(0.3, 600), FluxPoint(0.6, 1200)])
        #expect(intake.first == FluxPoint(0, 0))
        #expect(intake.last == FluxPoint(1, 1500))
        #expect(ThermalFluxMath.stepAt(intake, 0.45) == 600)
        let burn = ThermalFluxMath.burnCurve(series: [FluxPoint(0.5, 1000), FluxPoint(1, 2000)])
        #expect(ThermalFluxMath.linearAt(burn, 0.75) == 1500)
        #expect(GooseAccessibilityFormat.kcal(12_345.5) == "12,346")
    }

    @Test func interferometerBlendAndPrecomputedSnapshot() {
        let a = InterferometerSnapshot(with: [50, 52, 55, 53], without: [48, 47, 49, 50], polarity: .higherIsFavorable, adjusted: nil)
        let b = InterferometerSnapshot(with: (0..<20).map { 60 + Float($0 % 5) }, without: (0..<20).map { 50 + Float($0 % 3) },
                                       polarity: .higherIsFavorable, adjusted: nil)
        #expect(a != b)
        // Kotlin's `a + (b - a) * f` lands on `b` to within float rounding at f = 1; every other field is `b`'s exactly.
        let end = InterferometerSnapshot.blend(a, b, t: 1)
        #expect(zip(end.withNorm + end.withoutNorm + end.fractions, b.withNorm + b.withoutNorm + b.fractions).allSatisfy { abs($0 - $1) <= 1e-6 })
        #expect(end.summary == b.summary && end.withRugs == b.withRugs && end.withoutRugs == b.withoutRugs && end.isPowered == b.isPowered)
        // Kotlin `to.copy(arrays = ...)`: at t = 0 the geometry is `a`'s, the stats, tone and rugs are already `b`'s.
        let start = InterferometerSnapshot.blend(a, b, t: 0)
        #expect(start.withNorm == a.withNorm && start.withoutNorm == a.withoutNorm && start.fractions == a.fractions)
        #expect(start.withRugs == b.withRugs && start.summary == b.summary && start.tone == b.tone)
        #expect(InterferometerSnapshot.blend(a, a, t: 0.37) == a)
        let mid = InterferometerSnapshot.blend(a, b, t: 0.5)
        for i in 0..<InterferometerSnapshot.gridSize {
            #expect(mid.withNorm[i] == a.withNorm[i] + (b.withNorm[i] - a.withNorm[i]) * 0.5)
            #expect(mid.withoutNorm[i] == a.withoutNorm[i] + (b.withoutNorm[i] - a.withoutNorm[i]) * 0.5)
        }
        for i in 0..<3 { #expect(mid.fractions[i] == a.fractions[i] + (b.fractions[i] - a.fractions[i]) * 0.5) }
        // A retarget mid-morph starts from the frame last drawn (Kotlin `blend(previous, target, morph.value)`).
        let t0 = Date(timeIntervalSince1970: 0)
        var morph = InterferometerMorph(a)
        morph.retarget(to: b, drawnProgress: 0.3, reduceMotion: false, now: t0)
        #expect(morph.from == a && morph.to == b && morph.startedAt == t0) // settled: blends at 1, i.e. from = a
        morph.retarget(to: a, drawnProgress: 0.25, reduceMotion: false, now: t0.addingTimeInterval(0.1))
        #expect(morph.from == InterferometerSnapshot.blend(a, b, t: 0.25) && morph.to == a)
    }

    @Test func interferometerStoresItsSnapshot() {
        let b = InterferometerSnapshot(with: (0..<20).map { 60 + Float($0 % 5) }, without: (0..<20).map { 50 + Float($0 % 3) },
                                       polarity: .higherIsFavorable, adjusted: nil)
        // The view only stores the snapshot it is given.
        let view = CausalInterferometerView(metricLabel: "HRV", unit: "ms", compoundName: "Caffeine", snapshot: b,
                                            compoundColor: GooseColorRoles.dark.compoundPalette[0])
        #expect(view.target == b)
    }

    @Test func interferometerTextMatchesKotlin() {
        #expect(InterferometerSnapshot.signedText(1.25) == "+1.3")
        #expect(InterferometerSnapshot.signedText(-2) == "\u{2212}2")
        #expect(InterferometerSnapshot.signedText(0.04) == "+0.04")
        #expect(InterferometerSnapshot.signedText(0.001) == "0")
        let s = InterferometerSnapshot(with: [50, 52, 55, 53], without: [48, 47, 49, 50], polarity: .higherIsFavorable, adjusted: nil)
        #expect(s.withNorm.count == InterferometerSnapshot.gridSize)
        #expect(!s.isPowered)
        #expect(s.caption(metricLabel: "HRV", unit: "ms", compound: "Caffeine")
            == "HRV · — · Need 14 nights after and 14 without Caffeine to compare (4 and 4 of 14 so far)")
    }
}

/// A one-way flag shared between a test and the task it watches.
final class TestFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false

    func set() { lock.withLock { value = true } }
    var isSet: Bool { lock.withLock { value } }
}

/// Repo files for contract tests, found by walking up from this source (or `$GOOSE_NOOP_ANDROID` for a copied tree).
enum RepoFiles {
    struct Missing: Error { let path: String }

    static func url(_ relative: String, from file: String = #filePath) throws -> URL {
        var roots: [URL] = []
        var dir = URL(fileURLWithPath: file).deletingLastPathComponent()
        for _ in 0..<6 {
            roots.append(dir)
            dir.deleteLastPathComponent()
        }
        if let env = ProcessInfo.processInfo.environment["GOOSE_NOOP_ANDROID"] { roots.append(URL(fileURLWithPath: env)) }
        guard let root = roots.first(where: { FileManager.default.fileExists(atPath: $0.appendingPathComponent(relative).path) })
        else { throw Missing(path: relative) }
        return root.appendingPathComponent(relative)
    }
}
