import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI
import Testing
@testable import GooseiOS

/// iOS craft polish: the Core-14 primitive fixes every door inherits (no utility-page fade, header backing,
/// dock clearance, open chamfered `0`, separable compound inks, caption strips, needle clear of numerals) and the copy fixes
/// (one on-board count, no doubled word, no raw ids, typographic minus, worded strap pill, human month names).
@MainActor
struct CraftContractTests {
    private static var repoRoot: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<3 { root.deleteLastPathComponent() }
        return root
    }

    private func fixture(_ id: String) throws -> (snapshot: GooseGoldenSnapshot, bundle: GooseSnapshotBundle) {
        let snapshot = try GooseGoldenFixtureBoot.load(Self.repoRoot.appendingPathComponent("spec/golden-snapshots/\(id).json").path)
        return (snapshot, GooseSnapshotBundle(golden: snapshot))
    }

    // MARK: 5×7 numerals

    @Test func theZeroIsAnOpenChamferedOvalNeverABox() throws {
        let core = try #require(CoreMatrix.layout("0", pitch: 1))
        for corner in [CGPoint(x: 0.5, y: 0.5), CGPoint(x: 4.5, y: 0.5), CGPoint(x: 0.5, y: 6.5), CGPoint(x: 4.5, y: 6.5)] {
            #expect(!core.dots.contains(corner), "\(corner)")
        }
        #expect(!core.dots.contains(CGPoint(x: 2.5, y: 3.5)))   // open: no slash through the bowl, as on Android
        #expect(core.dots.count == 16)
    }

    /// A primary hero lights its dots in the theme's `contentPrimary` (never pure white), each dot a 0.36-pitch circle,
    /// with nothing drawn between them: the numeral carries no glow, as on Android.
    @Test func aPrimaryHeroIsLitInContentPrimaryWithNoGlowBetweenItsDots() throws {
        // At size 55 and 3x the pitch snaps to 17 px (`CoreMatrix.pixelPitch(5.5, displayScale: 3)`), so the `8` is
        // 85 × 119 px (one more if the renderer rounds the size up) and cell (column, row) is centred on pixel
        // ((column + 0.5) × 17, (row + 0.5) × 17).
        let numeral = GooseNumeral(value: "8", unit: nil, type: .focal(55), spoken: "8")
            .environment(\.gooseNumeralStyle, .dotMatrix)
            .environment(\.displayScale, 3)
            .environment(\.colorScheme, .dark)
            .environment(\.dynamicTypeSize, .large)
        let renderer = ImageRenderer(content: numeral)
        renderer.scale = 3
        let image = try #require(renderer.cgImage)
        try #require((85...86).contains(image.width) && (119...120).contains(image.height), "\(image.width) × \(image.height)")
        let width = image.width, height = image.height
        var bytes = [UInt8](repeating: 0, count: width * height * 4)
        let space = try #require(CGColorSpace(name: CGColorSpace.sRGB))
        bytes.withUnsafeMutableBytes { buffer in
            let context = CGContext(data: buffer.baseAddress, width: width, height: height, bitsPerComponent: 8,
                                    bytesPerRow: width * 4, space: space,
                                    bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
            context?.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        }
        // Rows run top-down in the buffer.
        func pixel(_ x: Int, _ y: Int) -> (red: Int, green: Int, blue: Int, alpha: Int) {
            let i = (y * width + x) * 4
            return (Int(bytes[i]), Int(bytes[i + 1]), Int(bytes[i + 2]), Int(bytes[i + 3]))
        }
        // The `8`'s top row lights cells 1, 2 and 3. Inside the middle dot the ink is `contentPrimary` (0xECEFF3), not
        // white (0xFFFFFF).
        let ink = GooseSwiftUITheme.standard.roles[.contentPrimary]
        let lit = pixel(42, 8)
        #expect(lit.alpha == 255)
        #expect(abs(lit.red - Int(ink.red)) <= 2 && abs(lit.green - Int(ink.green)) <= 2
                && abs(lit.blue - Int(ink.blue)) <= 2, "\(lit)")
        // Between two lit dots (their edges at x 31.6 and 36.4), at least 1.4 px from either edge, nothing is drawn: a
        // glow would light this gap.
        #expect(pixel(33, 8).alpha == 0 && pixel(34, 8).alpha == 0, "\(pixel(33, 8)) \(pixel(34, 8))")
        // Inside the `8`'s upper bowl (cell 2, 1: dark, its neighbours at least a pitch away) nothing is drawn either.
        #expect(pixel(42, 25).alpha == 0, "\(pixel(42, 25))")
        // The dot's radius is 0.36 pitch (6.1 px): down the middle dot's centre column it covers rows 2 to 14 only; a
        // 0.40 dot (6.8 px) would reach rows 1 and 15.
        #expect(pixel(42, 1).alpha == 0 && pixel(42, 15).alpha == 0, "\(pixel(42, 1)) \(pixel(42, 15))")
        #expect(pixel(42, 2).alpha > 0 && pixel(42, 14).alpha > 0, "\(pixel(42, 2)) \(pixel(42, 14))")
    }

    // MARK: Plots

    @Test func aCaptionedLaneReservesItsStripAboveTheData() {
        let lane = CGRect(x: 0, y: 40, width: 300, height: 80)
        let value = GooseCartesianPlotLayout.valueRect(lane, mode: .line, captioned: true)
        #expect(value.minY >= lane.minY + GooseCartesianPlotLayout.captionStrip)
        #expect(value.maxY <= lane.maxY)
        #expect(GooseCartesianPlotLayout.isCaptioned(lane, title: "HRV"))
        #expect(!GooseCartesianPlotLayout.isCaptioned(CGRect(x: 0, y: 0, width: 300, height: 20), title: "HRV"))
        #expect(!GooseCartesianPlotLayout.isCaptioned(lane, title: nil))
    }

    @Test func theNeedleNeverOverprintsAnHourNumeral() {
        let face = GoosePolarDialSpec.Face.horology
        #expect(PolarNeedleGeometry.crossesNumeral(fraction: face.fraction(hour: 16), face: face, radius: 150))
        #expect(!PolarNeedleGeometry.crossesNumeral(fraction: face.fraction(hour: 15), face: face, radius: 150))
        #expect(PolarNeedleGeometry.numeralInner < PolarNeedleGeometry.numeralRing - 0.05)
        #expect(PolarNeedleGeometry.tickInner > PolarNeedleGeometry.numeralRing + 0.05)
    }

    // MARK: Copy

    @Test func everyDoorCountsOnBoardTheSameWay() throws {
        let (_, bundle) = try fixture("01_twelve_simultaneous_multi_route")
        // One list, the core's (`substances.onBoard`, SHARED-044).
        let onBoard = JournalPage.onBoard(bundle).map(\.compoundId)
        let count = onBoard.count
        #expect(Set(onBoard) == Set(bundle.substances.onBoard.map(\.compoundId)))
        #expect(count > 1 && TodayOnBoard(bundle, levels: JournalLevels(bundle), figure: nil, isToday: true, atBed: nil).rows.count == count)

        // v4 pre-truncation full-membership parity (`CAP-54`): headline counts come strictly from
        // ChannelMembershipV4 (onBoardIds / ringedIds / omittedChannelIds), never from the capped 12-channel array.
        let v4Path = Self.repoRoot.appendingPathComponent("spec/golden-snapshots/v4/08_channel_overflow_18c.json")
        let v4Json = try String(contentsOf: v4Path, encoding: .utf8)
        let v4 = try GooseGoldenSnapshotV4.decodeStrict(v4Json)
        #expect(v4.today.channels.count == 12)
        #expect(v4.today.membership.onBoardIds.count == 15)
        #expect(v4.today.membership.ringedIds.count == 2)
        #expect(v4.today.membership.omittedChannelIds.count == 3)
        #expect(v4.today.membership.headlineSummary == "15 on board · 2 ringed · 3 omitted")
        #expect(TodayHorologyDial.membershipHeadline(v4.today.membership) == "15 on board · 2 ringed · 3 omitted")
    }

    @Test func rawCompoundIdsNeverReachTheScreen() {
        #expect(GooseAppModel.compoundShortName("testosterone_cyp") == "Unknown compound")
        #expect(GooseAppModel.compoundShortName("caffeine") == "Caffeine")
    }

    @Test func signedReadoutsUseTheTypographicMinus() {
        #expect(GooseFormat.signed(-1, digits: 0) == "\u{2212}1")
        #expect(GooseFormat.signed(-100, digits: 0).map { "\($0)m" } == "\u{2212}100m")
        #expect(AlignedNightsReading.relative(-45) == "\u{2212}45m")
    }

    // MARK: Dock runway, 24-hour clock, dial strokes, pinned Step / Fine row

    /// A page under the root dock keeps the dock's height, its 24 pt scrim and 16 pt of air under its last row.
    @Test func aPageUnderTheRootDockKeepsRunwayForTheDockAndItsScrim() {
        #expect(GooseCore14.rootDockHeight >= 64.7)
        #expect(GooseCore14.rootDockRunway(dockHeight: GooseCore14.rootDockHeight) == GooseCore14.rootDockHeight + 24 + 16)
        #expect(GooseCore14.rootDockRunway(dockHeight: 116) == 156)
        #expect(GooseCore14.rootDockRunway(dockHeight: 0) == 0)
        #expect(GooseCore14.rootDockRunway(dockHeight: .nan) == 0)
    }

    /// Every time of day reads 24-hour `HH:mm`, whatever the device's 12/24-hour setting or locale.
    @Test func everyClockIsTwentyFourHour() {
        let gmt = TimeZone(secondsFromGMT: 0) ?? .gmt
        #expect(GooseFormat.clock24(23 * 3600, gmt) == "23:00")
        #expect(GooseFormat.clock24(13 * 3600 + 5 * 60, gmt) == "13:05")
        #expect(GooseFormat.clock24(0, gmt) == "00:00")
        #expect(GooseFormatter.time(0, zone: .timeZone(gmt)) == "00:00")
        #expect(GooseFormatter.time(23 * 3600, zone: .timeZone(TimeZone(secondsFromGMT: 8 * 3600) ?? gmt)) == "07:00")
        #expect(GooseFormat.clock24(23 * 3600, TimeZone(secondsFromGMT: 8 * 3600) ?? gmt) == "07:00")
        #expect(GooseFormat.dayClock(23 * 3600, gmt).hasSuffix(" 23:00"))
        let american = Locale(identifier: "en_US")
        #expect(GooseAccessibilityFormat.clock(secondsOfDay: 0, locale: american) == "00:00")
        #expect(GooseAccessibilityFormat.clock(secondsOfDay: 86_399, locale: american) == "23:59")
        #expect(GooseAccessibilityFormat.clock(secondsOfDay: -5) == "00:00")
        #expect([6, 12, 18, 23].map { GooseAccessibilityFormat.hour($0, locale: american) } == ["06:00", "12:00", "18:00", "23:00"])
        #expect(GooseAccessibilityFormat.hour(24) == "00:00")
        // The one instant formatter the widget and Live Activity call (they used `Text(date, style: .time)`).
        #expect(GooseAccessibilityFormat.clock(Date(timeIntervalSince1970: 21 * 3600 + 7 * 60), timeZone: gmt) == "21:07")
        #expect(GooseAccessibilityFormat.clock(Date(timeIntervalSince1970: 0), timeZone: TimeZone(secondsFromGMT: -5 * 3600) ?? gmt) == "19:00")
    }

    /// Every radial stroke on the dial (needle, tick markers, gap hatching) follows one rule: beside an hour numeral it
    /// stops at the numeral band and resumes at the tick ring, so nothing crosses a numeral.
    @Test func noRadialStrokeCrossesAnHourNumeral() {
        let face = GoosePolarDialSpec.Face.horology
        let nearTwentyTwo = face.fraction(hour: 22.1)
        let split = PolarNeedleGeometry.radialSpans(fraction: nearTwentyTwo, inner: 0.56, outer: 0.97, face: face, radius: 144)
        #expect(split == [0.56...PolarNeedleGeometry.numeralInner, PolarNeedleGeometry.tickInner...0.97])
        for span in split {
            #expect(span.upperBound <= PolarNeedleGeometry.numeralInner || span.lowerBound >= PolarNeedleGeometry.tickInner)
        }
        // The needle's own stretch splits the same way.
        #expect(PolarNeedleGeometry.radialSpans(fraction: face.fraction(hour: 16), inner: 0.54, outer: 0.99, face: face,
                                                radius: 150) == [0.54...PolarNeedleGeometry.numeralInner, PolarNeedleGeometry.tickInner...0.99])
        let clear = face.fraction(hour: 21.5)
        #expect(PolarNeedleGeometry.radialSpans(fraction: clear, inner: 0.56, outer: 0.97, face: face, radius: 144) == [0.56...0.97])
        // A hatch that stops short of the band is never split; an empty stretch draws nothing.
        #expect(PolarNeedleGeometry.radialSpans(fraction: nearTwentyTwo, inner: 0.56, outer: 0.7, face: face, radius: 144) == [0.56...0.7])
        #expect(PolarNeedleGeometry.radialSpans(fraction: clear, inner: 0.9, outer: 0.9, face: face, radius: 144).isEmpty)
    }

    /// A ruler keeps its Step / Fine row under itself unless a capture sheet pins the row to its footer.
    @Test func aRulerDrawsItsStepAndFineRowUnlessACaptureSheetPinsIt() {
        let spec = ScaleSpec(mode: .pillRuler, min: 0, max: 400, value: 100, step: 40, unit: "mg",
                             action: CoreAction("r", "Ruler"))
        #expect(spec.showsGearRow && spec.canFine && !spec.fine && spec.gearStepText == "Step · 40 mg")
        let fine = ScaleSpec(mode: .pillRuler, min: 0, max: 400, value: 100, step: 40, fine: true, unit: "mg",
                             action: CoreAction("r", "Ruler"), showsGearRow: false)
        #expect(!fine.showsGearRow && fine.fine && fine.gearStepText == "Step · 10 mg")
        let worded = ScaleSpec(mode: .pillRuler, min: 0, max: 400, value: 100, step: 40, stepLabel: "Step · 5 min",
                               action: CoreAction("r", "Ruler"))
        #expect(worded.gearStepText == "Step · 5 min")
    }
}
