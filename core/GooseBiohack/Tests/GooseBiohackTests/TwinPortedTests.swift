import Foundation
@testable import GooseBiohack
import Testing

// Ports of `biohack-core/src/test/.../twin/{SchmittHysteresisResolver,GooseTwinAtlasLut,GoosePondAtlasLut,
// GoosePondSceneProjection,WorkoutProvenanceVerifier,ActivityUnlockLedger}Test.kt`. The two on-disk PNG checks stay in
// Kotlin: the atlases are `:app` resources, outside this package and its export.

// MARK: - SchmittHysteresisResolverTest

@Test func schmittHighEnforcesAsymmetricDeadbandAndHandlesNonFinite() throws {
    typealias S = SchmittHysteresisResolver
    #expect(try !S.schmittHigh(prev: false, value: 27.9, enterAtOrAbove: 28, exitAtOrBelow: 22))
    #expect(try S.schmittHigh(prev: false, value: 28.0, enterAtOrAbove: 28, exitAtOrBelow: 22))
    #expect(try S.schmittHigh(prev: true, value: 25.0, enterAtOrAbove: 28, exitAtOrBelow: 22))
    #expect(try S.schmittHigh(prev: true, value: 22.01, enterAtOrAbove: 28, exitAtOrBelow: 22))
    #expect(try !S.schmittHigh(prev: true, value: 22.0, enterAtOrAbove: 28, exitAtOrBelow: 22))
    #expect(try !S.schmittHigh(prev: true, value: .nan, enterAtOrAbove: 28, exitAtOrBelow: 22))
    #expect(try !S.schmittHigh(prev: true, value: .infinity, enterAtOrAbove: 28, exitAtOrBelow: 22))
    #expect(throws: PkInvalidArgument.self) { try S.schmittHigh(prev: false, value: 1, enterAtOrAbove: 22, exitAtOrBelow: 28) }
}

@Test func schmittLowEnforces34To36ChargeDeadband() throws {
    typealias S = SchmittHysteresisResolver
    #expect(try !S.schmittLow(prev: false, value: 34.0, enterBelow: 34, exitAtOrAbove: 36))
    #expect(try S.schmittLow(prev: false, value: 33.9, enterBelow: 34, exitAtOrAbove: 36))
    #expect(try S.schmittLow(prev: true, value: 34.5, enterBelow: 34, exitAtOrAbove: 36))
    #expect(try S.schmittLow(prev: true, value: 35.99, enterBelow: 34, exitAtOrAbove: 36))
    #expect(try !S.schmittLow(prev: true, value: 36.0, enterBelow: 34, exitAtOrAbove: 36))
    #expect(try !S.schmittLow(prev: true, value: nil, enterBelow: 34, exitAtOrAbove: 36))
    #expect(try !S.schmittLow(prev: true, value: .nan, enterBelow: 34, exitAtOrAbove: 36))
}

@Test func schmittMealElapsedHoldsThrough60To75MinuteDeadband() {
    typealias S = SchmittHysteresisResolver
    #expect(!S.schmittMealElapsed(prev: false, elapsedSec: nil))
    #expect(!S.schmittMealElapsed(prev: false, elapsedSec: -10))
    #expect(S.schmittMealElapsed(prev: false, elapsedSec: 3_599))
    #expect(!S.schmittMealElapsed(prev: false, elapsedSec: 3_600))
    #expect(S.schmittMealElapsed(prev: true, elapsedSec: 3_600))
    #expect(S.schmittMealElapsed(prev: true, elapsedSec: 4_499))
    #expect(!S.schmittMealElapsed(prev: true, elapsedSec: 4_500))
}

@Test func nightPreBedWindowWrapsMidnightAndRespectsEarlyBedtime() {
    func night(_ m: Int, _ bed: Int, _ sleep: Bool = false) -> Bool {
        SchmittHysteresisResolver.isInNightPreBedWindow(localMinuteOfDay: m, plannedBedtimeMinuteOfDay: bed, inSleepWindow: sleep)
    }
    #expect(!night(1319, 1380))
    #expect(night(1320, 1380) && night(1335, 1380) && night(90, 1380) && night(329, 1380))
    #expect(!night(330, 1380) && !night(365, 1380))
    #expect(!night(1259, 1320) && night(1260, 1320))
    for earlyBed in [1200, 1230, 1259, 1260] {
        #expect(!night(1199, earlyBed), "19:59 outside for bed \(earlyBed)")
        #expect(night(1200, earlyBed) && night(1290, earlyBed), "20:00 and 21:30 inside for bed \(earlyBed)")
    }
    #expect(!night(1319, 30) && night(1320, 30))
    #expect(night(420, 1380, true))
}

@Test func dwellLockAllowsUpwardPreemptionButBlocksPrematureRelaxation() {
    typealias S = SchmittHysteresisResolver
    #expect(S.resolveDwellLockedState(current: .caffeinePeak, rawTarget: .idlePerch, stateEnteredAtMs: 1_000, nowMs: 20_000) == .caffeinePeak)
    #expect(S.resolveDwellLockedState(current: .caffeinePeak, rawTarget: .idlePerch, stateEnteredAtMs: 1_000, nowMs: 31_000) == .idlePerch)
    #expect(S.resolveDwellLockedState(current: .postMealPeckGulp, rawTarget: .z4Z5Sprint, stateEnteredAtMs: 1_000, nowMs: 1_001) == .z4Z5Sprint)
}

@Test func solarBackdropApplies15MinuteHysteresisAndModalOverrides() {
    typealias S = SchmittHysteresisResolver
    #expect(S.resolveBackdropWithHysteresis(prev: .dayCove, localMinuteOfDay: 1060, sailingStateActive: false, sleepOrRestActive: false) == .dayCove)
    #expect(S.resolveBackdropWithHysteresis(prev: .dayCove, localMinuteOfDay: 1065, sailingStateActive: false, sleepOrRestActive: false) == .duskCove)
    #expect(S.resolveBackdropWithHysteresis(prev: .dayCove, localMinuteOfDay: 720, sailingStateActive: true, sleepOrRestActive: false)
            == .openWaterRegatta)
    #expect(S.resolveBackdropWithHysteresis(prev: .openWaterRegatta, localMinuteOfDay: 720, sailingStateActive: true, sleepOrRestActive: true)
            == .nightCampfireCove)
}

// MARK: - GooseTwinAtlasLutTest

private typealias Lut = GooseTwinAtlasLut

private func isLowerHex64(_ s: String) -> Bool { s.utf8.count == 64 && s.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) } }

@Test func atlasDimensionsAndSha256FormatAreValid() {
    #expect(Lut.atlasWidth == 480 && Lut.atlasHeight == 336 && Lut.backdropCellPx == 96 && Lut.charCellPx == 40)
    #expect(isLowerHex64(Lut.atlasSha256))
    #expect(Lut.gooseV1SocketWords.count == 48)
}

@Test func allBackdropsResolveInsideBand0WithoutOverlap() {
    #expect(TwinBackdrop.allCases.count == 5)
    var seenX = Set<Int>()
    for bd in TwinBackdrop.allCases {
        let rect = Lut.backdropUvRect(bd)
        let x = Lut.uvX(rect), y = Lut.uvY(rect), w = Lut.uvWidth(rect), h = Lut.uvHeight(rect)
        #expect(x == Lut.backdropSrcX(bd) && y == Lut.backdropSrcY(bd) && w == 96 && h == 96 && y == 0)
        #expect(x >= 0 && x + w <= Lut.atlasWidth, "backdrop \(bd) out of X bounds")
        #expect(seenX.insert(x).inserted, "duplicate backdrop X=\(x)")
    }
}

@Test func allBaseAnimsResolveInsideBand1AndWrapFramesSafely() {
    let starters: [TwinBaseAnim] = [.idlePerch, .waddle, .z4Z5Sprint, .postMealPeckGulp, .sleepLoaf, .batemanWiredEye, .breathworkFloat,
                                    .honkJump, .offWristSignpost]
    #expect(Set(starters).isSubset(of: Set(TwinBaseAnim.allCases)))
    #expect(!TwinBaseAnim.offWristSignpost.isGoosePresent && TwinBaseAnim.idlePerch.isGoosePresent && TwinBaseAnim.idlePerch.latchIdle)
    var seen = Set<[Int]>()
    for anim in TwinBaseAnim.allCases {
        for f in 0..<anim.frameCount {
            let rect = Lut.animUvRect(anim, f)
            let x = Lut.uvX(rect), y = Lut.uvY(rect), w = Lut.uvWidth(rect), h = Lut.uvHeight(rect)
            #expect(x == Lut.animSrcX(anim, f) && y == Lut.animSrcY(anim, f) && w == 40 && h == 40)
            #expect(x >= 0 && x + w <= Lut.atlasWidth && y >= 96 && y + h <= 256, "\(anim) f\(f) out of band 1")
            #expect(seen.insert([x, y]).inserted, "duplicate anim cell (\(x),\(y))")
            #expect(rect == Lut.animUvRect(anim, f + anim.frameCount * 3) && rect == Lut.animUvRect(anim, f - anim.frameCount))
        }
    }
}

@Test func allPropsAndAmbientFxResolveInsideBands2And3WithoutOverlap() {
    var occupied = Set<Int>()
    var overlaps = 0
    func claim(_ x: Int, _ y: Int, _ w: Int, _ h: Int) {
        for py in y..<(y + h) { for px in x..<(x + w) where !occupied.insert(py * Lut.atlasWidth + px).inserted { overlaps += 1 } }
    }
    for prop in TwinProp.allCases {
        let frames = Lut.propFrameCount(prop), sz = Lut.propSizePx(prop)
        #expect((1...4).contains(frames) && [12, 16, 24].contains(sz), "\(prop)")
        for f in 0..<frames {
            let rect = Lut.propUvRect(prop, f)
            let x = Lut.uvX(rect), y = Lut.uvY(rect), w = Lut.uvWidth(rect), h = Lut.uvHeight(rect)
            #expect(x == Lut.propSrcX(prop, f) && y == Lut.propSrcY(prop) && w == sz && h == sz)
            #expect(x >= 0 && x + w <= Lut.atlasWidth && y >= 256 && y + h <= Lut.atlasHeight, "\(prop) f\(f) out of bands 2-3")
            #expect(rect == Lut.propUvRect(prop, f - frames))
            claim(x, y, w, h)
        }
    }
    for fx in TwinAmbientFx.allCases {
        for f in 0..<fx.frameCount {
            let rect = Lut.ambientFxUvRect(fx, f)
            let x = Lut.uvX(rect), y = Lut.uvY(rect), w = Lut.uvWidth(rect), h = Lut.uvHeight(rect)
            #expect(w == fx.sizePx && h == fx.sizePx && x >= 0 && x + w <= Lut.atlasWidth && y >= 256 && y + h <= Lut.atlasHeight)
            claim(x, y, w, h)
        }
    }
    #expect(overlaps == 0)
}

@Test func socketBitfieldRoundTripIsExactAcrossFullDomainIncludingSignBit() throws {
    let cases: [[Int]] = [
        [4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 0, 0],
        [35, 35, 35, 35, 35, 35, 35, 35, 35, 35, 35, 35, 3, 3],
        [22, 9, 28, 11, 17, 23, 19, 35, 18, 31, 11, 8, 1, 2],
        [4, 35, 35, 4, 5, 34, 34, 5, 10, 29, 29, 10, 2, 1],
    ]
    for tc in cases {
        let word = try Lut.packSocketWord(headX: tc[0], headY: tc[1], beakX: tc[2], beakY: tc[3], backX: tc[4], backY: tc[5],
                                          feetX: tc[6], feetY: tc[7], mountX: tc[8], mountY: tc[9], auraX: tc[10], auraY: tc[11],
                                          headPitch: tc[12], footPhase: tc[13])
        let decoded = TwinSocket.allCases.flatMap { [Lut.socketX(word, $0), Lut.socketY(word, $0)] } + [Lut.headPitch(word), Lut.footPhase(word)]
        #expect(decoded == tc)
    }
    #expect(throws: PkInvalidArgument.self) {
        try Lut.packSocketWord(headX: 3, headY: 4, beakX: 4, beakY: 4, backX: 4, backY: 4, feetX: 4, feetY: 4, mountX: 4, mountY: 4,
                               auraX: 4, auraY: 4, headPitch: 0, footPhase: 0)
    }
}

@Test func allGeneratedSocketWordsAreWithinSafeBoundsAndPreventPortholeClipping() {
    for anim in TwinBaseAnim.allCases {
        for f in 0..<anim.frameCount {
            let word = Lut.socketWord(anim, f)
            #expect((0...3).contains(Lut.headPitch(word)) && (0...3).contains(Lut.footPhase(word)))
            for socket in TwinSocket.allCases {
                #expect((4...35).contains(Lut.socketX(word, socket)) && (4...35).contains(Lut.socketY(word, socket)), "\(anim) f\(f) \(socket)")
            }
            guard anim.isGoosePresent else { continue }
            for prop in TwinProp.allCases {
                let sock = Lut.propSocket(prop), sz = Lut.propSizePx(prop)
                let left = 28 + Lut.socketX(word, sock) - sz / 2 + prop.offsetX
                let top = 36 + Lut.socketY(word, sock) - sz / 2 + prop.offsetY
                #expect(left >= 4 && left + sz <= 92 && top >= 18 && top + sz <= 92, "\(prop) clips porthole on \(anim) f\(f)")
            }
        }
    }
}

// MARK: - GoosePondAtlasLutTest

@Test func pondAtlasDimensionsKeyholeGeometryAndSha256FormatAreValid() {
    typealias P = GoosePondAtlasLut
    #expect(P.pondAtlasWidth == 384 && P.pondAtlasHeight == 192 && P.pondWorldWidthPx == 192 && P.pondWorldHeightPx == 120)
    #expect(P.keyholeSrcX == 48 && P.keyholeSrcY == 12 && P.keyholeSizePx == 96)
    #expect(isLowerHex64(P.pondAtlasSha256))
}

@Test func dayAndNightPondBackdropsResolveInsideBand0WithoutOverlap() {
    #expect(PondBackdropTile.allCases.count == 2 && !PondBackdropTile.dayPond.isNight && PondBackdropTile.nightPond.isNight)
    let day = GoosePondAtlasLut.backdropUvRect(.dayPond), night = GoosePondAtlasLut.backdropUvRect(.nightPond)
    let dayRect: [Int] = [Lut.uvX(day), Lut.uvY(day), Lut.uvWidth(day), Lut.uvHeight(day)]
    let nightRect: [Int] = [Lut.uvX(night), Lut.uvY(night), Lut.uvWidth(night), Lut.uvHeight(night)]
    #expect(dayRect == [0, 0, 192, 120])
    #expect(nightRect == [192, 0, 192, 120])
}

@Test func allSixLandmarksAcrossThreeTiersAndCompanionSpritesResolveWithoutPixelOverlap() {
    #expect(PondLandmarkTile.allCases.count == 6)
    #expect(Set([PondSpriteTile.perthBlackSwan, .lilypadFrog, .tapWaterRipple]).isSubset(of: Set(PondSpriteTile.allCases)))
    var occupied = Set<Int>()
    var overlaps = 0
    func claim(_ x: Int, _ y: Int, _ w: Int, _ h: Int) {
        for py in y..<(y + h) { for px in x..<(x + w) where !occupied.insert(py * 384 + px).inserted { overlaps += 1 } }
    }
    for tile in PondLandmarkTile.allCases {
        for tier in 1...3 {
            let rect = GoosePondAtlasLut.landmarkUvRect(tile, tier)
            let x = Lut.uvX(rect), y = Lut.uvY(rect), w = Lut.uvWidth(rect), h = Lut.uvHeight(rect)
            #expect(w == 24 && h == 24 && x >= 0 && x + w <= 384 && y >= 120 && y + h <= 168, "\(tile) Lv.\(tier)")
            claim(x, y, w, h)
        }
        #expect(GoosePondAtlasLut.landmarkUvRect(tile, 1) == GoosePondAtlasLut.landmarkUvRect(tile, 0))
        #expect(GoosePondAtlasLut.landmarkUvRect(tile, 3) == GoosePondAtlasLut.landmarkUvRect(tile, 99))
    }
    for sp in PondSpriteTile.allCases {
        for f in 0..<sp.frameCount {
            let rect = GoosePondAtlasLut.spriteUvRect(sp, f)
            let x = Lut.uvX(rect), y = Lut.uvY(rect), w = Lut.uvWidth(rect), h = Lut.uvHeight(rect)
            #expect(w == sp.sizePx && h == sp.sizePx && x >= 0 && x + w <= 384 && y >= 120 && y + h <= 192, "\(sp) f\(f)")
            #expect(rect == GoosePondAtlasLut.spriteUvRect(sp, f + sp.frameCount * 2) && rect == GoosePondAtlasLut.spriteUvRect(sp, f - sp.frameCount))
            claim(x, y, w, h)
        }
    }
    #expect(overlaps == 0)
}

// MARK: - GoosePondSceneProjectionTest

@Test func sceneProjectionWorkedExamplesMatchSpecTable() throws {
    let cases: [[Int]] = [
        [1440, 3120, 350, 0, 7, 206, 446, 205, 395, 78, 119, 302, 120],
        [1080, 2340, 262, 0, 5, 216, 468, 216, 415, 82, 125, 317, 80],
        [1080, 2400, 262, 0, 5, 216, 480, 216, 427, 84, 128, 326, 80],
        [3120, 1440, 0, 300, 12, 260, 120, 235, 120, 22, 36, 94, 200],
        [1000, 1000, 120, 0, 5, 200, 200, 200, 176, 32, 53, 138, 80],
        [1440, 3120, 0, 0, 7, 206, 446, 205, 445, 89, 134, 338, 120],
    ]
    for ex in cases {
        let p = try #require(PondSceneProjection.create(width: ex[0], height: ex[1], reserveBottom: ex[2], reserveEnd: ex[3]))
        #expect([p.scale, p.columns, p.rows, p.playColumns, p.playRows, p.knotRows[1], p.knotRows[2], p.knotRows[3], 40 * p.gooseScale]
                == Array(ex.dropFirst(4)), "\(ex)")
    }
}

@Test func sceneKnotsAreStrictlyIncreasingForAllAspectRatios() {
    var bad: [[Int]] = []
    for w in stride(from: 120, through: 4000, by: 37) {
        for h in stride(from: 120, through: 4000, by: 37) {
            guard let p = PondSceneProjection.create(width: w, height: h) else { bad.append([w, h]); continue }
            if !zip(p.knotRows, p.knotRows.dropFirst()).allSatisfy({ $0 < $1 }) || p.knotRows.first != 0 || p.knotRows.last != p.playRows {
                bad.append([w, h])
            }
        }
    }
    #expect(bad.isEmpty, "\(bad.prefix(5))")
}

@Test func sceneProjectThenInverseRoundTripsAtEveryKnotAndAnchor() throws {
    let slots = PondLandmarkId.allCases.map(\.defaultSlot)
    let flora = GoosePondWorldEngine.activeLilypads(.high) + GoosePondWorldEngine.activeReeds(.high)
    var anchors: [(Float, Float)] = []
    for s in slots { anchors += [(Float(s.anchorX), Float(s.anchorY)), (s.standX, s.standY)] }
    for f in flora { anchors.append((Float(f.x), Float(f.y))) }
    for y in [0, 22, 36, 94, 120] { anchors.append((96, Float(y))) }
    anchors += [(12, 36), (180, 112)]
    for p in [try #require(PondSceneProjection.create(width: 1440, height: 3120, reserveBottom: 350)),
              try #require(PondSceneProjection.create(width: 3120, height: 1440, reserveEnd: 300))] {
        for (x, y) in anchors {
            let drawn = p.project(x, y)
            let restored = p.inverse(drawn.x / Float(p.scale), drawn.y / Float(p.scale))
            #expect(abs(p.projectColumn(x) - p.projectColumn(restored.x)) <= 0.501 && abs(p.projectRow(y) - p.projectRow(restored.y)) <= 0.501,
                    "(\(x), \(y))")
        }
    }
}

@Test func sceneGridCoversWindowWithNoLetterbox() throws {
    for (width, height) in [(1440, 3120), (2340, 1080), (191, 119), (331, 931)] {
        let p = try #require(PondSceneProjection.create(width: width, height: height))
        #expect(((p.columns - 1) * p.scale + 1...p.columns * p.scale).contains(width))
        #expect(((p.rows - 1) * p.scale + 1...p.rows * p.scale).contains(height))
    }
}

@Test func scenePlayfieldExcludesReserve() throws {
    let portrait = try #require(PondSceneProjection.create(width: 1440, height: 3120, reserveBottom: 350))
    let landscape = try #require(PondSceneProjection.create(width: 3120, height: 1440, reserveEnd: 300))
    #expect(portrait.project(96, 112).y < 2770)
    for id in PondLandmarkId.allCases {
        let x = Float(id.defaultSlot.anchorX), y = Float(id.defaultSlot.anchorY)
        #expect(portrait.project(x, y).y < 2770 && landscape.project(x, y).x < 2820, "\(id)")
    }
}

@Test func sceneQuadsAreIntegerSquareMultiples() throws {
    let p = try #require(PondSceneProjection.create(width: 1440, height: 3120, reserveBottom: 350))
    let anchor = p.project(96, 62)
    for size in PondSpriteTile.allCases.map(\.sizePx) + [GoosePondAtlasLut.landmarkCellPx] {
        let box = PondSceneRect.centered(anchor, size: p.scale * size)
        #expect(box.width == p.scale * size && box.width == box.height && box.left % p.scale == 0 && box.top % p.scale == 0)
    }
}

@Test func sceneZeroAndTinyWindowsAreSafe() throws {
    #expect(PondSceneProjection.create(width: 0, height: 0) == nil)
    #expect(PondSceneProjection.create(width: 191, height: 119)?.scale == 1)
    let tiny = try #require(PondSceneProjection.create(width: 1, height: 4))
    #expect(GoosePondBackdropRaster.rasterize(tiny, night: false).count == 4)
}

@Test func sceneSkyAndOutOfPlayfieldCellsRejectTaps() throws {
    let p = try #require(PondSceneProjection.create(width: 1000, height: 1000, reserveBottom: 120, reserveEnd: 60))
    let goose = PondSceneRect(left: 0, top: 0, width: 1000, height: 1000)
    for point in [PondScenePoint(5, 20), PondScenePoint(30, 880), PondScenePoint(941, 300)] {
        #expect(p.classify(point, minimumTouchPx: 48, goose: goose, cameos: [], landmarks: []) == nil, "\(point)")
    }
}

@Test func sceneHitPriorityIsGooseThenCameoThenLandmarkThenGround() throws {
    let p = try #require(PondSceneProjection.create(width: 192, height: 120))
    let tap = PondScenePoint(80, 60)
    let box = PondSceneRect(left: 75, top: 55, width: 12, height: 12)
    let away = PondSceneRect(left: 0, top: 0, width: 2, height: 2)
    let landmarks = PondLandmarkId.allCases.prefix(2).enumerated().map { i, id in
        PondLandmarkHitBox(id: id, anchor: PondScenePoint(77 + 2 * Float(i), 60), rect: box)
    }
    #expect(p.classify(tap, minimumTouchPx: 48, goose: box, cameos: [box], landmarks: landmarks) == .goose)
    #expect(p.classify(tap, minimumTouchPx: 48, goose: away, cameos: [box], landmarks: landmarks) == .cameo)
    #expect(p.classify(tap, minimumTouchPx: 48, goose: away, cameos: [], landmarks: landmarks) == .landmark(landmarks[1].id))
    #expect(p.classify(tap, minimumTouchPx: 48, goose: away, cameos: [], landmarks: []) == .ground(tap))
}

@Test func sceneMinimumTouchRectIs48Dp() {
    let box = PondSceneRect(left: 98, top: 98, width: 4, height: 4)
    #expect(box.contains(PondScenePoint(76, 76), minimum: 48))
    #expect(box.contains(PondScenePoint(123.9, 123.9), minimum: 48))
    #expect(!box.contains(PondScenePoint(124, 100), minimum: 48))
}

@Test func sceneSwimDepthAgreesOnBothSidesOfFoamLine() throws {
    let p = try #require(PondSceneProjection.create(width: 1080, height: 2340, reserveBottom: 262))
    var profile: [Float] = []
    var disagreements = 0
    for row in p.horizonRow..<p.playRows {
        let point = p.worldAtCell(p.playColumns / 2, row)
        let depth = GoosePondBackdropRaster.signedDepthAt(p, p.playColumns / 2, row)
        if (depth > GoosePondWorldEngine.swimDepthThreshold) != GoosePondWorldEngine.isGooseSwimmingAt(point.x, point.y) { disagreements += 1 }
        profile.append(depth)
    }
    #expect(disagreements == 0)
    #expect(profile.contains { $0 <= 0 } && profile.contains { (0...0.055).contains($0) }
            && profile.contains { $0 > GoosePondWorldEngine.swimDepthThreshold })
}

// MARK: - WorkoutProvenanceVerifierTest

private let liveBleRun = ArchiveWorkoutInput(sport: "Running", source: "manual", startEpochSec: 1_800_000_000, endEpochSec: 1_800_002_400,
                                             durationSec: 2_400, avgHr: 152, maxHr: 176, strain: 12.4, hrSampleCoverage: 0.91)

@Test func liveBleWorkoutWithManualSourcePassesWhileUnverifiedManualFormFails() {
    #expect(WorkoutProvenanceVerifier.verify(liveBleRun, morningChargePct: 78) == .verified(modality: .running, tierLabel: "TIER_A_OPTICAL_HR"))
    let manual = ArchiveWorkoutInput(sport: "Running", source: "manual", startEpochSec: 1_800_000_000, endEpochSec: 1_800_002_400,
                                     durationSec: 2_400, avgHr: 152)
    #expect(WorkoutProvenanceVerifier.verify(manual, morningChargePct: 78) == .rejected(.unverifiedManualEntry))
    var sparse = liveBleRun
    sparse.hrSampleCoverage = 0.42
    #expect(WorkoutProvenanceVerifier.verify(sparse, morningChargePct: 78) == .rejected(.unverifiedManualEntry))
}

@Test func carSpeedGpxSpoofingRejectedByVelocityEnvelope() {
    var run = ArchiveWorkoutInput(sport: "Running", source: "workout-files", startEpochSec: 1_800_000_000, endEpochSec: 1_800_001_800,
                                  durationSec: 1_800, avgHr: 148, maxHr: 166, strain: 10.5, distanceMeters: 45_000, hasRoutePolyline: true)
    #expect(WorkoutProvenanceVerifier.verify(run, morningChargePct: 80) == .rejected(.velocityImplausible))
    run.distanceMeters = 6_000
    #expect(WorkoutProvenanceVerifier.verify(run, morningChargePct: 80) == .verified(modality: .running, tierLabel: "TIER_A_OPTICAL_HR"))
}

@Test func syntheticFlatlineHrGeneratorRejected() {
    let cycle = ArchiveWorkoutInput(sport: "Cycling", source: "manual", startEpochSec: 1_800_000_000, endEpochSec: 1_800_003_600,
                                    durationSec: 3_600, avgHr: 145, maxHr: 146, strain: 11, hrStdDevBpm: 0.4)
    #expect(WorkoutProvenanceVerifier.verify(cycle, morningChargePct: 75) == .rejected(.flatlineSyntheticHr))
}

@Test func hevyLiftingSourcePassesWithoutRequiringHighEdwardsHr() {
    for sport in ["Strength Training", "Traditional Strength Training", "Functional Strength Training", "strength_training",
                  "Weight Training", "weight_training", "Strength"] {
        let lift = ArchiveWorkoutInput(sport: sport, source: "lifting", startEpochSec: 1_800_000_000, endEpochSec: 1_800_002_700,
                                       durationSec: 2_700)
        #expect(WorkoutProvenanceVerifier.verify(lift, morningChargePct: 70) == .verified(modality: .strength, tierLabel: "TIER_B_HEVY_LIFTING"),
                "\(sport)")
    }
}

@Test func nonFiniteDistanceAndStrainFailClosedWithoutBypassingGpsOrOpticalGuards() {
    var gps = ArchiveWorkoutInput(sport: "Running", source: "workout-files", startEpochSec: 1_800_000_000, endEpochSec: 1_800_002_400,
                                  durationSec: 2_400, distanceMeters: .infinity, hasRoutePolyline: true)
    #expect(WorkoutProvenanceVerifier.verify(gps, morningChargePct: 80) == .rejected(.velocityImplausible))
    gps.distanceMeters = .nan
    #expect(WorkoutProvenanceVerifier.verify(gps, morningChargePct: 80) == .rejected(.velocityImplausible))
    var nanStrain = ArchiveWorkoutInput(sport: "Running", source: "manual", startEpochSec: 1_800_000_000, endEpochSec: 1_800_002_400,
                                        durationSec: 2_400, avgHr: 150, maxHr: 175, strain: .nan)
    #expect(WorkoutProvenanceVerifier.verify(nanStrain, morningChargePct: 80) == .rejected(.unverifiedManualEntry))
    nanStrain.strain = .infinity
    #expect(WorkoutProvenanceVerifier.verify(nanStrain, morningChargePct: 80) == .rejected(.unverifiedManualEntry))
}

@Test func redChargeBelow34SuppressesHighStrainModalitiesIncludingOtherAerobicAndHeavyStrength() {
    var run = ArchiveWorkoutInput(sport: "Running", source: "my-whoop", startEpochSec: 1_800_000_000, endEpochSec: 1_800_003_600,
                                  durationSec: 3_600, avgHr: 158, maxHr: 180, strain: 15.2, hasZonesJson: true)
    #expect(WorkoutProvenanceVerifier.verify(run, morningChargePct: 28) == .rejected(.suppressedLowCharge))
    #expect(WorkoutProvenanceVerifier.verify(run, morningChargePct: 34) == .verified(modality: .running, tierLabel: "TIER_A_OPTICAL_HR"))
    run.sport = "Rowing"
    #expect(WorkoutProvenanceVerifier.verify(run, morningChargePct: 28) == .rejected(.suppressedLowCharge))
    run.sport = "Strength Training"
    run.strain = 12.4
    #expect(WorkoutProvenanceVerifier.verify(run, morningChargePct: 28) == .rejected(.suppressedLowCharge))
}

@Test func sameDayBikePlusRunWithin30MinGapDetectsTriathlonBrick() {
    let bike = ArchiveWorkoutInput(sport: "Cycling", source: "my-whoop", startEpochSec: 1_800_000_000, endEpochSec: 1_800_003_600,
                                   durationSec: 3_600, avgHr: 144, maxHr: 168, strain: 12.1, hasZonesJson: true)
    var run = ArchiveWorkoutInput(sport: "Running", source: "my-whoop", startEpochSec: 1_800_004_680, endEpochSec: 1_800_006_780,
                                  durationSec: 2_100, avgHr: 156, maxHr: 178, strain: 11.4, hasZonesJson: true)
    #expect(WorkoutProvenanceVerifier.resolveDayModalities([bike, run], morningChargePct: 82) == [.cycling, .running, .triathlon])
    run.startEpochSec = 1_800_006_300
    run.endEpochSec = 1_800_008_400
    #expect(!WorkoutProvenanceVerifier.resolveDayModalities([bike, run], morningChargePct: 82).contains(.triathlon))
}

// MARK: - ActivityUnlockLedgerTest

private func verifiedWorkout(_ sport: String, _ durationSec: Double, startSec: Int64 = 1_800_000_000, source: String = "manual") -> ArchiveWorkoutInput {
    let lifting = source == "lifting"
    return ArchiveWorkoutInput(sport: sport, source: source, startEpochSec: startSec, endEpochSec: startSec + Int64(durationSec),
                               durationSec: durationSec, avgHr: lifting ? nil : 148, maxHr: lifting ? nil : 174, strain: lifting ? nil : 12.2,
                               hrSampleCoverage: lifting ? nil : 0.92)
}

private func sampleEvidence(_ id: String, _ verdict: ProtocolState, adherencePct: Double = 92.9, confounderOverlapPct: Double = 7.1,
                            baselineCount: Int = 14, activeCount: Int = 14) -> EvidenceEntry {
    let confirmed = verdict == .confirmed
    return EvidenceEntry(
        evidenceId: id, trialId: "T-\(id)", hypothesisId: "H-\(id)", compound: "Tart Cherry Extract", doseMg: 480, primaryMetric: .hrvMs,
        expectedDirection: .increase, verdict: verdict,
        effect: BlockBootstrapResult(metric: .hrvMs, pointEstimate: confirmed ? 4.8 : -0.4, ciLower95: confirmed ? 1.6 : -2.1,
                                     ciUpper95: confirmed ? 7.9 : 1.2, baselineMeanResidual: 0, activeMeanResidual: confirmed ? 4.8 : -0.4,
                                     baselineCount: baselineCount, activeCount: activeCount, blockLengthDays: 3, bootstrapIterations: 2000,
                                     practicalThreshold: 3.0),
        adherencePct: adherencePct, confounderOverlapPct: confounderOverlapPct, observedConfounders: [], washoutCleanDays: 7,
        auditedAtEpochSec: 1_800_000_000, rationale: "Synthetic test verdict")
}

@Test func retroactive900DayReplayIsIdenticalAcrossShuffledOrders() throws {
    let start = try #require(PkLocalDate(iso: "2024-06-01"))
    let days = (0..<900).map { i -> ArchiveDayRecord in
        let worn = i % 11 != 0
        let workouts: [ArchiveWorkoutInput] =
            !worn ? []
            : i % 30 == 0 ? [verifiedWorkout("Sailing", 3_600)]
            : i % 15 == 0 ? [verifiedWorkout("Cycling", 3_600), verifiedWorkout("Running", 2_100, startSec: 1_800_004_200)]
            : i % 7 == 0 ? [verifiedWorkout("Running", 2_400)]
            : i % 9 == 0 ? [verifiedWorkout("Strength", 2_700, source: "lifting")]
            : []
        let evidence = i == 200 ? [sampleEvidence("E-200", .confirmed)] : i == 500 ? [sampleEvidence("E-500", .negative)] : []
        return ArchiveDayRecord(
            civilDateIso: start.plusDays(Int64(i)).description, wristValid: worn, chargePct: i % 19 == 0 ? 28 : 74,
            sleepMinutes: worn ? 455 : nil, dayStrain: i % 19 == 0 ? 4.2 : 11.4, restModeHonored: i % 19 == 0,
            bedtimeCaffeineMg: i % 5 == 0 ? 32 : 8, hasConfirmedPkDose: worn && i % 2 == 0, awake01to05Excursion: i == 42,
            activeTrialPhase: (180...199).contains(i) ? .activeStack : nil, auditedEvidenceEntries: evidence, workouts: workouts)
    }
    let ordered = ActivityUnlockLedger.evaluate(days)
    var rng = KotlinXorWow(seed: 7)
    var shuffled = days
    for i in stride(from: shuffled.count - 1, to: 0, by: -1) { shuffled.swapAt(i, Int(try rng.nextInt(until: Int32(i + 1)))) }
    shuffled += [days[10], days[200], days[500]]
    #expect(ordered.daysScanned == 900)
    #expect(ActivityUnlockLedger.evaluate(shuffled) == ordered)
    #expect(ActivityUnlockLedger.levelForXp(ordered.lifetimeXp) == ordered.level)
    #expect(ActivityUnlockLedger.levelForXp(11_420) == 45)
    #expect(ordered.level >= 42, "veteran level \(ordered.level)")
    let expectedUnlocked: [TwinPropId] = [.captainsHat, .tackingDinghyMount, .seaSprayAura, .carbonRunningShoes, .terrySweatband,
                                          .speedLinesAura, .pixelRoadBicycle, .triAeroHelmet, .tinyKettlebell, .knittedBayerBlanket,
                                          .campfireChair, .sleepCap, .labGoggles, .mokaEspressoPot, .miningHeadlamp0142, .occamsRazorCrest,
                                          .tinfoilNootropicCrown]
    #expect(expectedUnlocked.filter { !ordered.isUnlocked($0) }.isEmpty)
}

@Test func redDayRestModeParitySuppressesWorkoutGrindAndRewardsHonoredRest() {
    let grind = ActivityUnlockLedger.evaluate([ArchiveDayRecord(civilDateIso: "2026-12-01", wristValid: true, chargePct: 28, dayStrain: 15.8,
                                                                workouts: [verifiedWorkout("Running", 3_600)])])
    #expect(grind.verifiedRunningDays == 0 && !grind.isUnlocked(.terrySweatband) && grind.lifetimeXp == ActivityUnlockLedger.xpWornDay)
    var rest = ArchiveDayRecord(civilDateIso: "2026-12-01", wristValid: true, chargePct: 28, dayStrain: 4.2, restModeHonored: true)
    let restEval = ActivityUnlockLedger.evaluate([rest])
    #expect(restEval.honoredRestDays == 1 && restEval.isUnlocked(.knittedBayerBlanket))
    #expect(restEval.lifetimeXp == ActivityUnlockLedger.xpWornDay + ActivityUnlockLedger.xpRestHonoredParity)
    rest.dayStrain = 12.5
    let fake = ActivityUnlockLedger.evaluate([rest])
    #expect(fake.honoredRestDays == 0 && !fake.isUnlocked(.knittedBayerBlanket))
    let offWrist = ActivityUnlockLedger.evaluate((1...5).map {
        ArchiveDayRecord(civilDateIso: "2026-12-0\($0)", wristValid: false, dayStrain: 0, restModeHonored: true)
    })
    #expect(offWrist.honoredRestDays == 0 && offWrist.lifetimeXp == 0)
    #expect(!offWrist.isUnlocked(.knittedBayerBlanket) && !offWrist.isUnlocked(.campfireChair) && !offWrist.isUnlocked(.sourdoughLoaf))
    rest.dayStrain = .nan
    #expect(ActivityUnlockLedger.evaluate([rest]).honoredRestDays == 0)
}

@Test func editedSleepRequiresOpticalCoverageToUnlockSleepCap() {
    var days = (1...7).map {
        ArchiveDayRecord(civilDateIso: "2026-11-0\($0)", wristValid: true, sleepMinutes: 510, editedSleep: true, sleepHrCoverage: 0.35)
    }
    let spoof = ActivityUnlockLedger.evaluate(days)
    #expect(spoof.verifiedSleepNights == 0 && !spoof.isUnlocked(.sleepCap))
    for i in days.indices { days[i].sleepHrCoverage = 0.88 }
    let verified = ActivityUnlockLedger.evaluate(days)
    #expect(verified.verifiedSleepNights == 7 && verified.isUnlocked(.sleepCap))
}

@Test func karlPopperNullVerdictAwardsDoubleXpAndEpistemicGearWhileRejectingConfoundedOrZeroDayTrials() {
    func eval(_ e: EvidenceEntry) -> UnlockLedgerEvaluation {
        ActivityUnlockLedger.evaluate([ArchiveDayRecord(civilDateIso: "2026-12-01", wristValid: true, auditedEvidenceEntries: [e])])
    }
    let confirmed = eval(sampleEvidence("E-1", .confirmed))
    let popper = eval(sampleEvidence("E-2", .negative))
    #expect(confirmed.lifetimeXp == ActivityUnlockLedger.xpWornDay + 30 && popper.lifetimeXp == ActivityUnlockLedger.xpWornDay + 60)
    #expect(popper.popperNullVerdictCount == 1 && popper.isUnlocked(.occamsRazorCrest) && popper.isUnlocked(.tinfoilNootropicCrown))
    #expect(!confirmed.isUnlocked(.occamsRazorCrest))
    let fake = eval(sampleEvidence("E-3", .negative, adherencePct: 50, baselineCount: 0, activeCount: 0))
    #expect(fake.popperNullVerdictCount == 0 && !fake.isUnlocked(.occamsRazorCrest) && !fake.isUnlocked(.labGoggles))
    #expect(fake.lifetimeXp == ActivityUnlockLedger.xpWornDay)
}

@Test func splitMix64IsDeterministicAndAntiSaveScum() {
    let seed: Int64 = 0x1234_5678_9ABC_DEF0
    #expect(SplitMix64.mix(seed: seed, index: 42) == SplitMix64.mix(seed: seed, index: 42))
    #expect(SplitMix64.mix(seed: seed, index: 42) != SplitMix64.mix(seed: seed, index: 43))
    let u = SplitMix64.unitDouble(seed: seed, index: 7)
    #expect(u >= 0 && u < 1)
}
