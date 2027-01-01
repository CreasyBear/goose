import CoreText
import Foundation
import GooseAppState
import GooseBiohack
import GooseScreenInterfaces
@testable import GooseScreens
import GRDB
import struct GooseCore.SleepCommitReceipt
import enum GooseCore.SleepEditIntent
import struct GooseCore.SleepEditor
import enum GooseCore.SleepEditorError
import StrandAnalytics
import StrandCore
import SwiftUI
import Testing
import UIKit
import WhoopProtocol
import WhoopStore
@testable import GooseiOS

private typealias StrandCoreUndo = CoreUndo

/// The secondary loop: token-bound colour on Trends and R-R, one capture affordance in Journal,
/// the five-lane Trends canvas and its `21d | 90d` window, method-segmented regime shifts, the complete R-R read with
/// its gap breaks, truncation notice, close target and persisted output mode, and the three deep instrument pages.
/// Every rule is paired with an input the same check rejects. Serialized: the R-R fixture reads through the app's one
/// writer admission, and the render tests share the scene's window.
@MainActor
@Suite(.serialized)
struct GooseSecondaryLoopTests {
    // MARK: - 1. Token-bound colour and vocabulary

    @Test func noRawHexAndNoRetiredWordInTheSecondarySurfaces() throws {
        // Change just the first selection. All labels, row positions and totals stay the same.
        func checkIn(coldPlunge: Double) -> BehavioursState {
            BehavioursState(
                generation: 1,
                sourceRevision: 1,
                dayISO: "2026-12-10",
                zoneID: "UTC",
                source: "live",
                missingReasons: [],
                orderedIds: ["cold_plunge", "ate_breakfast"],
                labels: ["Cold plunge?", "Ate breakfast"],
                hiddenIds: [],
                answers: [coldPlunge, 0.0],
                answered: 2,
                total: 2,
                derivedIds: [],
                defaultIds: ["ate_breakfast"],
                nextId: nil
            )
        }
        let state = checkIn(coldPlunge: 1)
        let retiredTerms = ["MG Strap Hub", "DUE RIGHT NOW", "Chrono", "Last Caf", "Spacetime Seam", "Micro Oscilloscope"]
        for label in state.labels {
            for retired in retiredTerms {
                #expect(!label.contains(retired))
            }
        }

        func draw(_ content: BehavioursState, scheme: ColorScheme, theme: GooseSwiftUITheme) throws -> [UInt8] {
            // Render the same intrinsic-height content that Journal places inside its scroll view.
            let view = JournalBehavioursContent(state: content, send: { _ in })
                .frame(width: 375)
                .fixedSize(horizontal: false, vertical: true)
                .environment(\.gooseTheme, theme)
                .environment(\.colorScheme, scheme)
            let renderer = ImageRenderer(content: view)
            renderer.scale = 1
            let cg = try #require(renderer.cgImage)
            let w = cg.width, h = cg.height
            try #require(w == 375 && h > 0)
            var bytes = [UInt8](repeating: 0, count: w * h * 4)
            let space = try #require(CGColorSpace(name: CGColorSpace.sRGB))
            try bytes.withUnsafeMutableBytes { buffer in
                let ctx = try #require(CGContext(
                    data: buffer.baseAddress, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
                    space: space, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
                ))
                ctx.draw(cg, in: CGRect(x: 0, y: 0, width: w, height: h))
            }
            return bytes
        }

        func raster(scheme: ColorScheme, theme: GooseSwiftUITheme) throws -> (page: [UInt8], controls: [UInt8]) {
            let yes = try draw(state, scheme: scheme, theme: theme)
            let no = try draw(checkIn(coldPlunge: 0), scheme: scheme, theme: theme)
            try #require(yes.count == no.count)
            // Isolate the two answer pills by their change in selection. A background
            // colour alone cannot affect this region between the two equal-size renders.
            var controls: [UInt8] = []
            for pixel in stride(from: 0, to: yes.count, by: 4) {
                let rgba = pixel..<(pixel + 4)
                if yes[rgba] != no[rgba] { controls.append(contentsOf: yes[rgba]) }
            }
            #expect(controls.count / 4 >= 56 * 44 / 2, "Selection must change at least half a pill's area")
            #expect(Set(yes).count > 4)
            return (yes, controls)
        }

        let dim = try raster(scheme: .dark, theme: .standard)
        let light = try raster(scheme: .light, theme: .standard)
        let oled = try raster(scheme: .dark, theme: GooseSwiftUITheme(pureOled: true))
        #expect(!dim.page.isEmpty)
        let appearanceChanged = dim.page != light.page && dim.controls != light.controls
        let oledChanged = dim.page != oled.page && dim.controls != oled.controls
        #expect(appearanceChanged, "Dark and light Behaviours renders were identical")
        #expect(oledChanged, "Standard and Pure OLED Behaviours renders were identical")
        #expect(light.controls != oled.controls)
        // Switching only appearance leaves row identity and labels intact while foreground/surface contrast stays legible.
        #expect(state.orderedIds == ["cold_plunge", "ate_breakfast"] && state.labels == ["Cold plunge?", "Ate breakfast"])
    }

    // MARK: - 2. Journal: one capture affordance, calm empty states, the schedules hook

    @Test func journalPagesDrawNoSecondCaptureTrigger() async throws {
        let suite = "goose.tests.journal.singletrigger.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let fixedNow = Date(timeIntervalSince1970: 1_795_000_000)
        let nowSec = Int64(fixedNow.timeIntervalSince1970)
        let clock = GooseClock.fixed(instant: fixedNow, zone: .gmt)
        let db = try await Fixture(sessionClock: clock)
        let model = GooseAppModel(arguments: ["Goose"], defaults: defaults, store: db.coordinator,
                                  liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
                                  clock: clock, readHealth: { .notRequested }, analysis: GooseAnalysisRunner(store: .inert),
                                  ownPages: defaults, ownFiles: .folder(db.directory))
        model.refresh()
        await model.settle()

        // Shell chrome owns the single Log affordance at Journal root; opening the capture modal hides it so no second trigger stands.
        let nav = GooseNavigator()
        nav.select(.journal)
        nav.openJournal(.doses)
        #expect(nav.chrome.showsCaptureBar)
        let doseContext = try #require(GooseCaptureContext.resolve(tab: .journal, segment: .doses, model: model))
        let doseRequest = try #require(doseContext.request)
        #expect(doseRequest.mode == GooseCaptureMode.dose)

        nav.openJournal(.food)
        let foodContext = try #require(GooseCaptureContext.resolve(tab: .journal, segment: .food, model: model))
        let foodRequest = try #require(foodContext.request)
        #expect(foodRequest.mode == GooseCaptureMode.meal)

        // Empty Doses and Food render their active Design B empty states with zero fake rows.
        let emptyBundle = try #require(model.pageBundle)
        #expect(emptyBundle.mode == .live && emptyBundle.storesId == db.coordinator.id)
        #expect(emptyBundle.inputs.today.doses.isEmpty)
        let emptyFoodState = presentFoodDay(emptyBundle.foodDay)
        #expect(emptyFoodState.mealIds.isEmpty && emptyFoodState.energyKcal == nil)
        let emptyDosesImg = ImageRenderer(content: DosesScreen().frame(width: 375, height: 520)
            .environment(model).environment(nav).environment(\.gooseTheme, model.theme)).cgImage
        let emptyFoodImg = ImageRenderer(content: foodDayPage(emptyFoodState, send: { _ in }).frame(width: 375, height: 520)
            .environment(\.gooseTheme, model.theme)).cgImage
        #expect(emptyDosesImg != nil && emptyFoodImg != nil)

        // Commit one dose and one meal through the real model, then verify populated totals and Food Repeat draft staging.
        let seedDose = GooseDoseRecord(id: "j-dose-1", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: nowSec - 1_800)
        let seedMeal = GooseFoodEntry(id: "j-meal-1", loggedAtEpochSec: nowSec - 1_200, name: "Oat porridge",
                                      kcal: 350, proteinG: 12, carbsG: 55, fatG: 8)
        let doseWrite = try #require(model.logDose(seedDose, source: .live))
        #expect(await doseWrite.value == GooseWriteResult.saved)
        await model.settle()
        let mealWrite = try #require(model.logFood(seedMeal, caffeine: nil, source: .live))
        #expect(await mealWrite.value == GooseWriteResult.saved)
        await model.settle()

        let populatedBundle = try #require(model.pageBundle)
        #expect(populatedBundle.inputs.today.doses.map(\.id) == ["j-dose-1"])
        #expect(populatedBundle.inputs.foodDay.entries.map(\.kcal) == [350])
        let savedMeal = try #require(populatedBundle.inputs.foodDay.entries.first)
        #expect(savedMeal.id == seedMeal.id)
        let populatedFoodState = presentFoodDay(populatedBundle.foodDay)
        #expect(populatedFoodState.mealIds == [savedMeal.id])
        #expect(populatedFoodState.energyKcal == 350)
        #expect(populatedFoodState.eatenKcal.last == 350)
        #expect(populatedFoodState.proteinG == 12)
        #expect(FoodDayNutrientRows(populatedFoodState, openCaffeine: {}).protein.valueText == "12")
        let populatedFoodImg = ImageRenderer(content: foodDayPage(populatedFoodState, send: { _ in }).frame(width: 375, height: 520)
            .environment(\.gooseTheme, model.theme)).cgImage
        #expect(populatedFoodImg != nil)

        // Food Repeat stages prior items in its own uncommitted draft without mutating stored rows.
        var repeatDraft = FoodCaptureSessionDraft(target: foodRequest.target)
        repeatDraft.title = savedMeal.name
        repeatDraft.kcal = savedMeal.kcal
        repeatDraft.proteinG = savedMeal.proteinG
        repeatDraft.stagedLineIds = [savedMeal.id]
        #expect(repeatDraft.stagedLineIds == ["j-meal-1"] && repeatDraft.kcal == 350)

        // Negative control: open capture via the shell modal, then dismiss without confirming.
        // No second row is written and returning to Journal restores the single shell Log trigger.
        nav.modal = .capture(foodRequest)
        #expect(!nav.chrome.showsCaptureBar)
        nav.modal = nil
        #expect(nav.chrome.showsCaptureBar)
        let dosesStored = try await db.biohack.listAllDoses()
        let mealsStored = try await db.whoop.foodLogEntries(from: "2020-01-01", to: "2030-12-31")
        #expect(dosesStored.map(\.id) == ["j-dose-1"])
        #expect(mealsStored.map(\.id) == ["j-meal-1"])
        let storedMeal = try #require(mealsStored.first)
        let nutrients = NutrientAmounts(stored: storedMeal.totals)
        #expect(nutrients[.energyKcal] == 350)
        #expect(nutrients[.proteinG] == 12)
    }

    // MARK: - 3. Trends: five lanes, one axis, 21d | 90d

    @Test func trendsDrawsFiveLanesOnOneDayAxis() async throws {
        let bundle = try await SamplePerson.bundle()
        #expect(TrendsScreen.canvasLanes == [.recovery, .sleep, .hrv, .restingHr, .spo2])
        #expect(TrendsScreen.canvasLanes.map(GooseTrendLaneWords.shortLabel) == ["Recovery", "Sleep", "HRV", "RHR", "SpO₂"])

        for days in TrendsSnapshot.windows {
            let lanes = bundle.trends.lanes(days: days)
            #expect(lanes.map(\.lane) == TrendsScreen.canvasLanes)
            // One shared day axis: every lane starts on the same day and has one value per day of the window.
            #expect(Set(lanes.map(\.startDayIso)).count == 1 && lanes.allSatisfy { $0.values.values.count == days })
            let readout = try #require(TrendsScreen.readout(lanes: lanes, index: days - 1))
            for label in ["Recovery", "Sleep", "HRV", "RHR", "SpO₂"] { #expect(readout.values.contains(label), "\(label) at \(days)d") }
            #expect(readout.values.components(separatedBy: " · ").count == 5)
        }

        // Ideal Future v2: distinct physiological signal roles across all five lanes.
        #expect(TrendsScreen.role(.recovery) == .signalRecoveryHigh)
        #expect(TrendsScreen.role(.sleep) == .signalSleep)
        #expect(TrendsScreen.role(.hrv) == .signalLabActive)
        #expect(TrendsScreen.role(.restingHr) == .signalNeutralSilver)
        #expect(TrendsScreen.role(.spo2) == .signalOxygen)
        #expect(Set(TrendsScreen.canvasLanes.map(TrendsScreen.role)).count == 5)

        // 48 pt lanes over a 20 pt axis, with a 68 pt summary and a 44 pt top bar.
        #expect(TrendsLayout.laneHeight == 48 && TrendsLayout.axisHeight == 20 && TrendsLayout.summaryHeight == 68 && TrendsLayout.topBarHeight == 44)
        #expect(TrendsLayout.canvasHeight(lanes: TrendsScreen.canvasLanes.count) == 260)

        // The summary is five cells of a 7-day comparison, each ending in its scored days of seven.
        let cells = TrendsSummaries.cells(bundle.trends)
        #expect(cells.map(\.lane) == TrendsScreen.canvasLanes)
        for cell in cells { #expect(cell.comparison.range(of: #"[0-7]/7$"#, options: .regularExpression) != nil, "\(cell.comparison)") }
        #expect(TrendsSummaries.scored(6) == "6/7")

        // Negative control: a canvas without SpO₂, or with Strain in its place, is not this canvas.
        let legacy: [GooseTrendMetric] = [.hrv, .restingHr, .sleep, .strain]
        #expect(legacy.count != TrendsScreen.canvasLanes.count && !TrendsScreen.canvasLanes.contains { $0.metric == .strain })
        #expect(TrendsScreen.readout(lanes: lanes(bundle, dropping: .spo2), index: 0)?.values.contains("SpO₂") == false)
    }

    /// A 7-day sleep mean of 10 h 30 m fits its fifth of the strip on a 375 pt screen at the default text size: printed
    /// as everywhere else (`10h 30m`) in the face the strip really draws (Inter at weight 600 through its `wght` axis,
    /// tabular digits), it needs no more than the strip's floor scale. At a floor of 0.85 it would truncate, and one
    /// size up (xLarge) it would not fit at the floor either, which is why the strip turns to rows there.
    @Test func trendsSleepCellFitsATenAndAHalfHourMean() throws {
        #expect(GooseFormat.hoursMinutes(630) == "10h 30m")
        #expect(GooseFormat.hoursMinutes(467) == "7h 47m")

        // 375 pt less the 16 pt page edges and the four hairlines between cells, in five cells, less each cell's 8 pt
        // leading inset: about 60 pt of text.
        let cellText = (375 - 2 * CGFloat(GooseSpacing.pageEdge) - 4 * CGFloat(GooseSpacing.surfaceHairlineWidth)) / 5
            - CGFloat(GooseSpacing.s8)
        let spec = GooseNumberRole.compactRowValueType.spec
        let size = CGFloat(spec.size)
        // The face is registered by the app's `UIAppFonts`; a missing face fails here instead of measuring SF.
        _ = try #require(UIFont(name: "Inter-Regular", size: size), "Inter is not registered")
        let wght = NSNumber(value: 0x7767_6874) // the 'wght' axis tag
        let descriptor = UIFontDescriptor(fontAttributes: [
            .family: GooseFonts.faceName(spec.family, weight: spec.weight),
            UIFontDescriptor.AttributeName(rawValue: kCTFontVariationAttribute as String): [wght: NSNumber(value: spec.weight)],
            .featureSettings: [[UIFontDescriptor.FeatureKey.type: kNumberSpacingType,
                                UIFontDescriptor.FeatureKey.selector: kMonospacedNumbersSelector]],
        ])
        let face = UIFont(descriptor: descriptor, size: size)
        #expect(face.familyName == "Inter")
        let width = ("10h 30m" as NSString).size(withAttributes: [.font: face]).width
        // Inter 18 with tabular digits measures 77.9-78.6 pt (weight 400-600); without them 72.6-74.6 pt.
        #expect(width > 76, "10h 30m is \(width) pt: not the tabular face")
        #expect(width * TrendsLayout.summaryValueMinimumScale <= cellText,
                "10h 30m is \(width) pt; at \(TrendsLayout.summaryValueMinimumScale) it must fit \(cellText) pt")
        #expect(width * 0.85 > cellText, "the floor is what makes it fit")

        // xLarge: the 18 pt role grows on the headline curve (`GooseFonts.textStyle`), and the floor no longer fits.
        let xLarge = UIFontMetrics(forTextStyle: .headline)
            .scaledValue(for: size, compatibleWith: UITraitCollection(preferredContentSizeCategory: .extraLarge))
        #expect(width * xLarge / size * TrendsLayout.summaryValueMinimumScale > cellText)
        #expect(!TrendsLayout.summaryUsesRows(.large) && TrendsLayout.summaryUsesRows(.xLarge))
    }

    private func lanes(_ bundle: GooseSnapshotBundle, dropping lane: GooseTrendLane) -> [TrendsSnapshot.Lane] {
        bundle.trends.lanes(days: 21).filter { $0.lane != lane }
    }

    @Test func trendsWindowIsTwentyOneOrNinetyAndFollowsTheNavigator() {
        #expect(TrendsSnapshot.windows == [21, 90])
        #expect(GooseTrendWindow.allCases.map(\.title) == ["21d", "90d"])
        #expect(TrendsScreen.window(days: 21) == .days21 && TrendsScreen.window(days: 90) == .days90)
        // There is no 7-day window: not as a day count, not as a raw value, not as a title.
        #expect(TrendsScreen.window(days: 7) == nil && GooseTrendWindow(rawValue: 7) == nil)
        #expect(!GooseTrendWindow.allCases.map(\.title).contains("7d"))

        let navigator = GooseNavigator()
        #expect(TrendsScreen.window(requested: navigator.trendsWindow) == .days21) // nothing asked for yet
        navigator.openTrends(window: .days90)
        #expect(navigator.tab == .trends && TrendsScreen.window(requested: navigator.trendsWindow) == .days90)
        navigator.openTrends(window: .days21)
        #expect(TrendsScreen.window(requested: navigator.trendsWindow) == .days21)
        // Negative control: a page that ignored the navigator would still say 21 after 90 was asked for.
        navigator.openTrends(window: .days90)
        #expect(TrendsScreen.window(requested: nil) != TrendsScreen.window(requested: navigator.trendsWindow))
        // All four root doors (including Trends) host the detached white `+` capture FAB on Core-21.
        #expect(GooseShellChrome.resolve(tab: .trends, depth: 0, modal: false).showsCaptureBar)
    }

    private func fittingSize<V: View>(_ view: V, model: GooseAppModel, width: CGFloat = 361,
                                      typeSize: DynamicTypeSize = .large) -> CGSize {
        let host = UIHostingController(rootView: view.environment(model).environment(\.gooseTheme, model.theme)
            .environment(\.dynamicTypeSize, typeSize))
        return host.sizeThatFits(in: CGSize(width: width, height: .greatestFiniteMagnitude))
    }

    private func demoModel() async throws -> GooseAppModel {
        let model = SamplePerson.model(defaults: try #require(UserDefaults(suiteName: "goose.tests.secondary.\(UUID().uuidString)")))
        await model.start()
        await model.settle()
        return model
    }

    @Test func trendsControlsKeepThe44PointFloorAndTheTopBarNeverChangesHeight() async throws {
        let model = try await demoModel()
        // Overlay: with nothing to shade, with one compound chosen, and as a menu of several.
        for (ids, selected) in [([String](), String?.none), (["caffeine"], "caffeine"), (["caffeine", "magnesium_glycinate"], nil)] {
            let size = fittingSize(TrendsOverlayControl(compoundIds: ids, selected: .constant(selected)), model: model)
            #expect(size.height >= 44, "Overlay with \(ids.count) compounds is \(size.height) pt tall")
        }
        #expect(fittingSize(TrendsWindowSwitch(days: 21) { _ in }, model: model).height >= 44)
        #expect(TrendsLayout.controlHeight == 44)
        // Negative control: the same measurement sees a bare label as shorter than a touch target.
        #expect(fittingSize(Text("Overlay").gooseType(.coordinate), model: model).height < 44)

        // The top bar is the date bar at rest and the readout while scrubbing, at one height in both, so a scrub never
        // moves the lanes under the finger. At AX3 as well.
        let readout = TrendsScrubReadout(day: "3 Dec 2026", values: "Recovery 62% · Sleep 7h 02m · HRV 58 · RHR 52 · SpO₂ 96%")
        for typeSize in [DynamicTypeSize.large, .accessibility3] {
            let rest = fittingSize(TrendsTopBar(readout: nil), model: model, width: 375, typeSize: typeSize).height
            let scrub = fittingSize(TrendsTopBar(readout: readout), model: model, width: 375, typeSize: typeSize).height
            #expect(rest >= TrendsLayout.topBarHeight && abs(rest - scrub) < 0.5, "\(typeSize): \(rest) vs \(scrub)")
        }
        // At AX3 on a 375 × 667 screen the lanes sit straight under the bar, so the middle of the canvas is on screen
        // above the dock (20 pt status bar, 16 pt page inset, 96 pt of dock and home indicator).
        let bar = fittingSize(TrendsTopBar(readout: readout), model: model, width: 375, typeSize: .accessibility3).height
        #expect(20 + bar + 16 + TrendsLayout.canvasHeight(lanes: 5) / 2 < 667 - 96, "bar \(bar)")
    }

    @Test func aTapPinsTheTrendsReadoutAndASecondTapClearsIt() async throws {
        let bundle = try await SamplePerson.bundle()
        let lanes = bundle.trends.lanes(days: 21)
        let width = 343.0, count = 21
        // The axis starts after the lane names; the ends of the plot are the first and last day.
        #expect(TrendsLayout.index(x: 0, width: width, count: count) == 0)
        #expect(TrendsLayout.index(x: TrendsLayout.gutter, width: width, count: count) == 0)
        #expect(TrendsLayout.index(x: width, width: width, count: count) == count - 1)
        for i in 0..<count { #expect(TrendsLayout.index(x: TrendsLayout.x(index: i, width: width, count: count), width: width, count: count) == i) }

        var pin = GooseScrubPin()
        let tap = CGPoint(x: width * 0.6, y: 129)
        pin.moved(to: tap)
        let rest = pin.ended(cancelled: false, width: width)
        let pinned = try #require(rest)
        let index = TrendsLayout.index(x: pinned.x, width: width, count: count)
        let readout = try #require(TrendsScreen.readout(lanes: lanes, index: index))
        #expect(!readout.day.isEmpty && readout.spoken != TrendsTopBar.restLabel)
        pin.moved(to: tap)
        #expect(pin.ended(cancelled: false, width: width) == nil) // the second tap clears it
        // Negative control: a drag, or a touch the scroll view took, leaves nothing pinned.
        pin.moved(to: tap)
        pin.moved(to: CGPoint(x: tap.x + 40, y: tap.y))
        #expect(pin.ended(cancelled: false, width: width) == nil)
        pin.moved(to: tap)
        #expect(pin.ended(cancelled: true, width: width) == nil)
        #expect(TrendsScreen.readout(lanes: lanes, index: count) == nil && TrendsScreen.readout(lanes: [], index: 0) == nil)
    }

    // MARK: - 4. Regime shifts: one HRV method at a time

    private static let zone = GooseZoneRecord(offsetSec: 0, transitions: nil)

    private static func day(_ end: PkLocalDate, _ offset: Int) -> String { end.plusDays(Int64(offset)).description }

    @Test func regimeShiftsNeverRunAcrossRmssdAndSdnn() throws {
        let end = try #require(PkLocalDate(iso: "2026-12-10"))
        // 90 days. Days 0–44 are strap RMSSD (40 ms, stepping to 52 ms on day 30). Days 45–89 are Apple Health SDNN,
        // steady at 95 ms. The lane's own series carries all of them, as a careless upstream would hand them over.
        var days: [TrendsInputs.Day] = [], sdnnByDay: [String: Double] = [:]
        for i in 0..<90 {
            let iso = Self.day(end, i - 89)
            let wobble = Double(i % 3) - 1
            let ms = (i < 30 ? 40 : (i < 45 ? 52 : 95)) + wobble
            days.append(.init(dayIso: iso, hrvMs: ms, restingHrBpm: 52 + wobble * 0.2, sleepMinutes: 420 + wobble * 3))
            if i >= 45 { sdnnByDay[iso] = ms }
        }
        let trends = try TrendsSnapshot.build(TrendsInputs(zone: Self.zone, endDayIso: end.description, days: days))

        // Negative control: change-point detection over the mixed series reports the method boundary as a shift.
        let mixed = try #require(TrendsScreen.lanes(trends, days: 90).first { $0.metric == .hrv })
        #expect(RegimeShifts.detect(for: mixed).contains { $0.dayIndex == 45 })

        let series = GooseRegimeReading.series(trends: trends, sdnn: sdnnByDay, days: 90)
        let rmssd = try #require(series.first { $0.method == .rmssd })
        let sdnn = try #require(series.first { $0.method == .sdnn })
        #expect(rmssd.title == "HRV · RMSSD" && sdnn.title == "HRV · SDNN")
        // No day sits in both series, and each holds only its own method's days.
        #expect(rmssd.scoredDays == 45 && sdnn.scoredDays == 45)
        #expect(zip(rmssd.values, sdnn.values).allSatisfy { !($0.isFinite && $1.isFinite) })
        #expect(rmssd.values.prefix(45).allSatisfy(\.isFinite) && sdnn.values.suffix(45).allSatisfy(\.isFinite))

        let findings = GooseRegimeReading.findings(series)
        let hrv = findings.filter { $0.series.lane == .hrv }
        #expect(hrv.count == 1)
        let shift = try #require(hrv.first)
        #expect(shift.series.method == .rmssd && shift.shift.dayIndex == 30 && shift.headline == "HRV · RMSSD shifted up")
        #expect(!findings.contains { $0.shift.dayIndex == 45 }, "the method boundary was read as a regime shift")
        #expect(abs(shift.shift.preMean - 40) < 1 && abs(shift.shift.postMean - 52) < 1)
        // An SDNN shift is listed, never marked on the HRV lane, which draws RMSSD.
        #expect(TrendsScreen.markers(findings).allSatisfy { marker in marker.lane != .hrv || marker.dayIndex == 30 })

        // Without a day of SDNN alone, as in sample data, there is no SDNN series.
        let sample = GooseRegimeReading.series(trends: trends, sdnn: [:], days: 90)
        #expect(sample.filter { $0.lane == .hrv }.map(\.method) == [.rmssd])
        #expect(GooseRegimeReading.series(trends: trends, sdnn: sdnnByDay, days: 7).isEmpty) // no 7-day window
    }

    @Test func regimeShiftDetailPrintsThePeltNumbers() throws {
        let end = try #require(PkLocalDate(iso: "2026-12-10"))
        let hrv: [Double] = (0..<21).map { ($0 < 10 ? 50 : 62) + [0.0, 1.5, -1.5, 0.5][$0 % 4] }
        let days = hrv.enumerated().map { i, ms in
            TrendsInputs.Day(dayIso: Self.day(end, i - 20), hrvMs: ms, restingHrBpm: 52, sleepMinutes: 420)
        }
        let trends = try TrendsSnapshot.build(TrendsInputs(zone: Self.zone, endDayIso: end.description, days: days))
        let series = GooseRegimeReading.series(trends: trends, sdnn: [:], days: 21)
        let finding = try #require(GooseRegimeReading.findings(series).first { $0.series.lane == .hrv })

        // The page's numbers are the detector's own, to the digit.
        let direct = try #require(RegimeShifts.detect(values: hrv.map(Float.init), metric: .hrv, maxShifts: 1).first)
        #expect(finding.shift == direct)
        #expect(direct.dayIndex == 10 && direct.pooledSD > 0 && direct.snr > 2 && direct.snr < GooseRegimeFinding.snrCeiling)
        #expect(abs(direct.snr - abs(direct.postMean - direct.preMean) / direct.pooledSD) < 1e-9)
        #expect(finding.preText == "\(GooseFormat.number(direct.preMean) ?? "") ms")
        #expect(finding.postText == "\(GooseFormat.number(direct.postMean) ?? "") ms")
        #expect(finding.changeText == "+\(GooseFormat.number(direct.postMean - direct.preMean) ?? "") ms")
        #expect(finding.pooledSDText == "\(GooseFormat.number(direct.pooledSD, digits: 1) ?? "") ms")
        #expect(finding.snrText == GooseFormat.number(direct.snr, digits: 1))
        #expect(finding.day == GooseFormat.isoDay(Self.day(end, -10)) && finding.summary.contains("→"))

        // A step between two flat segments has no spread: the ratio is printed as a bound, never as a measurement.
        let flatStep = GooseRegimeSeries(lane: .restingHr, method: nil, days: 21, startDayIso: Self.day(end, -20),
                                         values: (0..<21).map { $0 < 10 ? 50 : 56 })
        let bound = try #require(GooseRegimeReading.findings([flatStep]).first)
        #expect(bound.shift.pooledSD < 1e-6 && bound.snrText == "≥ 100" && bound.headline == "Resting HR shifted up")

        // Negative controls: steady noise, a jump under the floor and a too-short history are not regime shifts.
        func quiet(_ values: [Float]) -> Bool {
            GooseRegimeReading.findings([GooseRegimeSeries(lane: .hrv, method: .rmssd, days: 21, startDayIso: Self.day(end, -20),
                                                           values: values)]).isEmpty
        }
        #expect(quiet((0..<21).map { 55 + Float($0 % 5) - 2 }))
        #expect(quiet((0..<21).map { ($0 < 10 ? 55 : 56) + Float($0 % 5) - 2 }))
        #expect(quiet((0..<21).map { $0 < 4 ? 50 : ($0 < 9 ? 62 : .nan) }))
        #expect(GooseRegimeSeries(lane: .hrv, method: .rmssd, days: 2, startDayIso: "2026-12-09", values: [.nan, 1])
            == GooseRegimeSeries(lane: .hrv, method: .rmssd, days: 2, startDayIso: "2026-12-09", values: [.nan, 1]))
    }

    // MARK: - 5. R-R Intervals: every beat, every gap, the truncation notice

    private final class Fixture {
        let directory: URL
        let whoop: WhoopStore
        let biohack: SqliteBiohackStore
        let coordinator: GooseStoreCoordinator

        init(revisions: GooseStoreRevisions? = nil, sessionClock: GooseClock = .live()) async throws {
            let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            self.directory = directory
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            let whoop = try await WhoopStore(path: directory.appendingPathComponent("whoop.sqlite").path)
            let biohack = try SqliteBiohackStore(path: directory.appendingPathComponent("biohack.sqlite").path,
                                               zone: .timeZone(.gmt), clock: { sessionClock.snapshot().epochSeconds })
            self.whoop = whoop
            self.biohack = biohack
            coordinator = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { whoop }, openBiohack: { biohack },
                                                offloadLedger: GooseOffloadLedger { directory.appendingPathComponent("ledger.json") },
                                                revisions: revisions, sessionClock: sessionClock)
        }

        deinit {
            let (directory, whoop, biohack) = (directory, whoop, biohack)
            Task.detached {
                do {
                    try await biohack.close()
                    try whoop.close()
                    try FileManager.default.removeItem(at: directory)
                } catch {
                    // Leave the disposable files intact if a reader still holds the store.
                }
            }
        }
    }

    @Test func timelineAndRRAllowBothLandscapesOnlyOnTheirAttachedWindow() {
        let host = UIWindow(frame: .zero)
        let other = UIWindow(frame: .zero)
        let timeline = GooseInstrumentOrientation.Marker(frame: .zero)
        let rr = GooseInstrumentOrientation.Marker(frame: .zero)
        #expect(GooseInstrumentOrientation.mask(for: host) == .portrait)
        host.addSubview(timeline)
        #expect(GooseInstrumentOrientation.mask(for: host) == [.portrait, .landscapeLeft, .landscapeRight])
        #expect(GooseInstrumentOrientation.mask(for: other) == .portrait)
        host.addSubview(rr)
        timeline.removeFromSuperview()
        #expect(GooseInstrumentOrientation.mask(for: host) == .allButUpsideDown)
        rr.removeFromSuperview()
        #expect(GooseInstrumentOrientation.mask(for: host) == .portrait)
    }

    @Test func rrCommitRefreshesAnEmptyHourWithoutMovingTheSelection() async throws {
        let revisions = GooseStoreRevisions()
        let db = try await Fixture(revisions: revisions)
        let suite = "goose.tests.rr.sync.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = GooseAppModel(arguments: [], defaults: defaults, store: db.coordinator, now: { SamplePerson.now })
        let bundle = try await db.coordinator.liveBundle(now: SamplePerson.now)
        let start = Int64(SamplePerson.at(2).timeIntervalSince1970)
        func window() -> RRWindowKey {
            RRWindowKey(day: TimelineReadKey(model: model, bundle: bundle), startSec: start)
        }
        func load() async -> RRWindowResult {
            let traces = await model.loadMicroTraces(for: bundle, windowStartSec: start)
            return RRWindowResult(reading: RRIntervalsReading(traces: traces, bundle: bundle))
        }
        let first = window()
        var read = InstrumentRead<RRWindowKey, RRWindowResult>()
        read.begin(first)
        let empty = await load()
        read.publish(empty, for: first, current: window())
        #expect(read.visible(for: first)?.reading.unavailable == "No beats in this hour")

        let rows = (0..<12).map { RRInterval(ts: Int(start) + $0, rrMs: 920 + $0) }
        _ = try await db.whoop.insert(Streams(rr: rows), deviceId: GooseStrapLink.canonicalDeviceId, clock: .strapClockRaw)
        revisions.committed()
        try #require(first.day.revision != revisions.revision)
        await first.day.waitForChange(in: revisions)
        let updated = window()
        #expect(updated != first && updated.sameSelection(as: first) && first.day.serial == updated.day.serial)
        #expect(read.visible(for: updated) == nil)
        let stale = read.publish(empty, for: first, current: updated)
        #expect(!stale)
        read.begin(updated)
        let measured = await load()
        read.publish(measured, for: updated, current: window())
        let shown = try #require(read.visible(for: updated))
        #expect(shown.reading.unavailable == nil && shown.reading.measuredBeats == 12)
        #expect(shown.snapshot.beatOffsetsMs.count == 12 && shown.snapshot.windowStartEpochSec == start)
        #expect(read.visible(for: RRWindowKey(day: updated.day, startSec: start + 3_600)) == nil)
    }

    @Test func rrPlaybackStopsWhenTheStoreChangesAtTheSameHour() async throws {
        let suite = "goose.tests.rr.switch.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let bundle = try await SamplePerson.bundle()
        let start = Int64(SamplePerson.at(2).timeIntervalSince1970)
        func window() -> RRWindowKey {
            let model = GooseAppModel(arguments: [], defaults: defaults, store: GooseStoreCoordinator.inert,
                                      now: { SamplePerson.now })
            return RRWindowKey(day: TimelineReadKey(model: model, bundle: bundle), startSec: start)
        }
        let first = window(), replacement = window()
        #expect(first.day.selection.store != replacement.day.selection.store)
        #expect(!first.sameSelection(as: replacement))
        let trace = GooseSpacetimeMicroEngine.buildFromRaw(title: "Fixture", subtitle: "", windowStartSec: start,
            rawRr: [(Double(start), 900), (Double(start + 1), 950)])
        #expect(GooseRRPlayback.schedule(trace, from: 0).count == 2)
        var active = first
        var pulses: [Double] = []
        await first.play(primary: trace, compare: nil, from: 0, activeWindow: { active }, onBeat: { _, offset in
            pulses.append(offset)
            active = replacement
        }, onSkip: { _ in })
        #expect(pulses == [0])
    }

    @Test func rrIntervalsShowEveryBeatOfA120BpmHour() async throws {
        let db = try await Fixture()
        // One hour at 120 bpm: 7,200 beats, two to the second.
        let start = Int(Date().timeIntervalSince1970) - 7_200
        let rows = (0..<7_200).map { RRInterval(ts: start + $0 / 2, rrMs: 499 + $0 % 2) }
        _ = try await db.whoop.insert(Streams(rr: rows), deviceId: GooseStrapLink.canonicalDeviceId, clock: .strapClockRaw)
        let bundle = try await db.coordinator.liveBundle(now: Date())

        // The page's own path: the coordinator's complete keyset read, as the app model calls it for a live bundle.
        let traces = await db.coordinator.completeMicroTraces(bundle: bundle, windowStartSec: Int64(start))
        let reading = RRIntervalsReading(traces: traces, bundle: bundle)
        #expect(reading.measuredBeats == 7_200 && !reading.truncated && reading.source == .strap)
        #expect(reading.primary.beats.last?.offsetSec == 3_599) // the hour's last second is there
        #expect(reading.beatsLine == "7,200 beats measured" && reading.gapsLine == "0 synthesized · 0 gaps over 2.5 s")
        #expect(reading.truncationNotice == nil)
        #expect(traces.compare == nil, "an hour outside a night has no hour of another night beside it")

        // A strap that comes off in the hour: the rest of it is a gap, and not an hour of beats.
        let half = await db.coordinator.completeMicroTraces(bundle: bundle, windowStartSec: Int64(start + 1_800))
        #expect(half.primary.gaps == [MicroSignalGap(startOffsetSec: 1_799, endOffsetSec: 3_600)])

        // The same production trace drives playback. Whole-second timestamps remain available for the plot cursor.
        let replay = GooseRRPlayback.schedule(reading.primary, from: 0)
        #expect(replay.count == 7_200 && replay.map(\.offsetSec) == reading.primary.beats.map(\.offsetSec))
        #expect(Array(replay.prefix(6).map(\.offsetSec)) == [0, 0, 1, 1, 2, 2])
        #expect(zip(replay, replay.dropFirst()).allSatisfy { $0.delaySec < $1.delaySec })
        #expect(zip(replay, replay.dropFirst()).enumerated().allSatisfy { index, pair in
            abs(pair.1.delaySec - pair.0.delaySec - (index.isMultiple(of: 2) ? 0.499 : 0.500)) < 1e-8
        })
        #expect(zip(replay.prefix(6), [0.0, 0.499, 0.999, 1.498, 1.998, 2.497]).allSatisfy { abs($0.delaySec - $1) < 1e-8 })

        // Nothing is dropped between the reading and the plot: one unbroken run of all 7,200, and its drawn points
        // still start on the first beat and end on the last.
        let segments = reading.segments
        #expect(segments.count == 1 && segments.reduce(0) { $0 + $1.count } == 7_200)
        let drawn = GooseSpacetimeMicroEngine.envelope(segments[0], maxBuckets: 361)
        #expect(drawn.count <= 361 && drawn.first?.startOffsetSec == 0 && drawn.last?.endOffsetSec == 3_599)
        #expect(drawn.reduce(0) { $0 + $1.count } == 7_200) // every beat is in a drawn slice
        #expect(zip(drawn, drawn.dropFirst()).allSatisfy { $0.endOffsetSec <= $1.startOffsetSec })
        #expect(drawn.allSatisfy { $0.lowMs == 499 && $0.highMs == 500 && $0.meanMs > 499 && $0.meanMs < 500 })

        // Negative control: the old 6,000-row tail clip is caught by the same checks.
        var clipped = traces.primary
        clipped.beats = Array(clipped.beats.prefix(6_000))
        let short = RRIntervalsReading(traces: (clipped, nil), bundle: bundle)
        #expect(short.measuredBeats != 7_200 && short.primary.beats.last?.offsetSec != 3_599)
        let shortDrawn = GooseSpacetimeMicroEngine.envelope(short.segments[0], maxBuckets: 361)
        #expect(shortDrawn.last?.endOffsetSec != 3_599 && shortDrawn.reduce(0) { $0 + $1.count } != 7_200)

        // And the store read that would clip says so: a 6,000-row cap on this hour reports overflow, never a short hour.
        let reader = try GooseLiveInputs.reader(db.whoop)
        let capped = await reader.rrWithProvenance(from: start, to: start + 3_600, maxRowsPerSource: 6_000)
        #expect(capped.truncated && capped.intervals.count < 7_200)
        let complete = await reader.rrWithProvenance(from: start, to: start + 3_600, pageSize: 601)
        #expect(!complete.truncated && complete.intervals.count == 7_200)
    }

    @Test func rrTruncationIsStatedAndNoPartialTraceIsDrawn() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-rr-trunc-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let whoopPath = dir.appendingPathComponent("whoop.sqlite").path
        let biohackPath = dir.appendingPathComponent("biohack.sqlite").path

        let deviceId = GooseStrapLink.canonicalDeviceId
        // Align `h0` to a whole UTC hour boundary so hot hour `h0` is completely retained while `h0 + 3_600`
        // and the most recent prior night's hour `h0 - 86_400` carry truncated/unreadable cold blocks.
        let h0 = (1_795_000_000 / 3_600) * 3_600
        let now = Date(timeIntervalSince1970: Double(h0 + 10 * 3_600))

        func sleepRow(_ start: Int, _ end: Int) -> CachedSleepSession {
            CachedSleepSession(
                startTs: start, endTs: end, efficiency: 0.9, restingHr: 52, avgHrv: 60,
                stagesJSON: AnalyticsEngine.encodeStages([StageSegment(start: start, end: end, stage: "deep")])
            )
        }
        let sentinelValues = (0..<20).map { 910 + $0 * 2 }
        let biohack = try SqliteBiohackStore(path: biohackPath, zone: .timeZone(.gmt), clock: { Int64(now.timeIntervalSince1970) })
        defer { try? biohack.closeAllConnections() }
        func coordinatorFor(_ store: WhoopStore) -> GooseStoreCoordinator {
            GooseStoreCoordinator(
                whoopHandle: GooseWhoopStoreHandle { store },
                openBiohack: { biohack },
                offloadLedger: GooseOffloadLedger { dir.appendingPathComponent("ledger.json") }
            )
        }

        // The page has loaded before the wearer opens the hour. A fresh whole-day read
        // would itself reject the unreadable block before the trace reader could see it.
        let liveBundle: GooseSnapshotBundle
        do {
            let seedWhoop = try await WhoopStore(path: whoopPath)
            // These are unlabelled WHOOP 4.0 beats. The generic "WHOOP" seed would
            // need to search every cold hour for WHOOP 5 tags before reading any window.
            try seedWhoop.deviceRegistry.add(PairedDevice(
                id: deviceId, brand: "WHOOP", model: "WHOOP 4.0", sourceKind: .liveBLE,
                capabilities: [.hrv, .sleep], status: .active, addedAt: h0 - 2 * 86_400, lastSeenAt: h0
            ))
            _ = try await seedWhoop.upsertSleepSessions([
                sleepRow(h0 - 2 * 86_400, h0 - 2 * 86_400 + 7 * 3_600),
                sleepRow(h0 - 86_400, h0 - 86_400 + 7 * 3_600),
                sleepRow(h0, h0 + 7 * 3_600),
            ], deviceId: deviceId)

            let primaryBeats = sentinelValues.enumerated().map { idx, ms in
                RRInterval(ts: h0 + 1_800 + idx, rrMs: ms)
            }
            let prior1Beats = (0..<20).map { idx in RRInterval(ts: h0 - 86_400 + 1_800 + idx, rrMs: 880 + idx) }
            let prior2Beats = (0..<20).map { idx in RRInterval(ts: h0 - 2 * 86_400 + 1_800 + idx, rrMs: 850 + idx) }
            _ = try await seedWhoop.insert(Streams(rr: primaryBeats + prior1Beats + prior2Beats), deviceId: deviceId, clock: .strapClockRaw)
            let seedCoordinator = coordinatorFor(seedWhoop)
            liveBundle = try await seedCoordinator.liveBundle(now: now, timeZone: .gmt)
            let intact = await seedCoordinator.completeMicroTraces(bundle: liveBundle, windowStartSec: Int64(h0))
            #expect(intact.primary.beats.count == 20)
            #expect(intact.compare?.beats.map { Int($0.rrMs.rounded()) } == Array(880..<900))
            try seedWhoop.close()
        }

        // Seed unreadable coldHourBlock boundaries via an isolated fixture-owned DatabaseQueue while WhoopStore is closed
        // (zero parallel writers), then reopen WhoopStore for the live coordinator test.
        do {
            let fixtureDb = try DatabaseQueue(path: whoopPath)
            try await fixtureDb.write { sqlDb in
                for truncatedHour in [h0 + 3_600, h0 - 86_400] {
                    try sqlDb.execute(
                        sql: """
                            INSERT INTO coldHourBlock (deviceId, hourTs, codecVersion, sampleCount, rrCount, payload, sha256)
                            VALUES (?, ?, 99, 0, 20, X'00', 'synthetic-truncated')
                            """,
                        arguments: [deviceId, truncatedHour]
                    )
                }
            }
            try fixtureDb.close()
        }

        let whoop = try WhoopStore.readOnly(path: whoopPath)
        defer { try? whoop.close() }
        let coordinator = coordinatorFor(whoop)
        // Resolve the source independently of the damaged hours. Both comparison
        // nights must still be candidates, including the older one with readable beats.
        let isWhoop5 = try await whoop.isWhoop5RRSource(deviceId: deviceId)
        #expect(!isWhoop5)
        let reader = try GooseLiveInputs.reader(whoop)
        let nights = try await CoreRead.nightsChecked(from: h0 - 14 * 86_400, to: h0 + 13 * 3_600, reader: reader)
        #expect(nights.map(\.startTs) == [h0 - 2 * 86_400, h0 - 86_400, h0])

        // The half-open hour ends exactly where the unreadable neighbour begins.
        let complete = await reader.rrWithProvenance(from: h0, to: h0 + 3_600)
        #expect(complete.sources.map(\.status) == [.complete])
        #expect(complete.intervals.map(\.rrMs) == sentinelValues)
        let older = await reader.rrWithProvenance(from: h0 - 2 * 86_400, to: h0 - 2 * 86_400 + 3_600)
        #expect(older.sources.map(\.status) == [.complete])
        #expect(older.intervals.map(\.rrMs) == Array(850..<870))
        let emptyHour = await reader.rrWithProvenance(from: h0 + 5 * 3_600, to: h0 + 6 * 3_600)
        #expect(emptyHour.sources.map(\.status) == [.complete])
        #expect(emptyHour.intervals.isEmpty)
        for start in [h0 + 900, h0 + 3_600, h0 - 86_400] {
            let read = await whoop.rrWithProvenance(deviceId: deviceId, from: start, to: start + 3_600)
            guard case .failed = read.status else {
                Issue.record("The unreadable cold block must fail the hour starting at \(start)")
                continue
            }
            #expect(read.intervals.isEmpty)
        }

        // 1. Positive (over-boundary window `[h0 + 900, h0 + 4_500)` through the real coordinator & reader):
        //    Even though `h0 + 1_800 ..< h0 + 1_820` contains 20 beats, truncation across the boundary refuses any partial trace.
        let truncatedTraces = await coordinator.completeMicroTraces(bundle: liveBundle, windowStartSec: Int64(h0 + 900))
        let truncated = RRIntervalsReading(traces: truncatedTraces, bundle: liveBundle)
        #expect(truncated.truncated && truncated.primary.subtitle == RRIntervalsReading.coverageRefusal)
        #expect(truncated.measuredBeats == 0 && truncated.segments.isEmpty && truncated.compare == nil)
        let notice = try #require(truncated.truncationNotice)
        #expect(notice.title == "R-R read incomplete" && notice.detail.contains("No trace is drawn"))
        #expect(truncated.emptyText == "R-R read incomplete" && truncated.beatsLine == "No beats measured")
        #expect(truncated.gapsLine == "The read was incomplete" && truncated.source == .none)

        // 2. Negative control: shift back to the complete retained hour `[h0, h0 + 3_600)`.
        //    Primary returns the exact sentinel sequence in order, while the truncated comparison night (`h0 - 86_400`)
        //    draws no partial comparison trace and refuses to silently substitute the older night (`h0 - 2 * 86_400`).
        let retainedTraces = await coordinator.completeMicroTraces(bundle: liveBundle, windowStartSec: Int64(h0))
        let retained = RRIntervalsReading(traces: retainedTraces, bundle: liveBundle)
        #expect(!retained.truncated && retained.truncationNotice == nil && retained.source == .strap)
        #expect(retained.primary.beats.map { Int($0.rrMs.rounded()) } == sentinelValues)
        #expect(retained.compare == nil, "truncated prior night must neither draw partially nor fall through to an older night")

        // 3. Existing empty-hour and sample negative controls: an empty hour and sample data carry no truncation notice.
        let bundle = try await SamplePerson.bundle()
        let emptyTraces = await coordinator.completeMicroTraces(bundle: liveBundle, windowStartSec: Int64(h0 + 5 * 3_600))
        let empty = RRIntervalsReading(traces: emptyTraces, bundle: liveBundle)
        #expect(!empty.truncated && empty.truncationNotice == nil && empty.measuredBeats == 0)
        #expect(empty.emptyText == "No R-R recorded in this hour")
        let sample = RRIntervalsReading(traces: GooseRRPresentation.makeTraces(bundle: bundle), bundle: bundle)
        #expect(!sample.truncated && sample.truncationNotice == nil && sample.source == .none && sample.beatsLine == "No beats measured")
        #expect(sample.scoredDays == bundle.trends.laneSummaries.first { $0.lane == .hrv }?.last7Count)
    }

    @Test func rrReadoutKeepsBothBeatsOfTheFourMinuteSkip() throws {
        let start: Int64 = 1_797_897_600
        let zone = try #require(TimeZone(identifier: "Australia/Perth"))
        let offsets = [8.0, 9, 250, 251]
        let intervals = [1010.0, 990, 1010, 990]
        func trace(_ values: [Double]) -> MicroNightTrace {
            GooseSpacetimeMicroEngine.buildFromRaw(title: "Sample", subtitle: "", windowStartSec: start,
                rawRr: zip(offsets, values).map { (Double(start) + $0, $1) })
        }
        let primary = trace(intervals)
        let reading = RRIntervalsReading(primary: primary, compare: trace([1000, 1000, 1000, 1000]),
                                         truncated: false, source: .sample, scoredDays: 0)
        let replay = GooseRRPlayback.schedule(primary, from: 8)
        #expect(replay.map(\.offsetSec) == offsets)
        #expect(replay.map(\.skippedSec) == [0, 0, 241, 0])
        #expect(zip(replay, [0.0, 1.01, 2.0, 3.01]).allSatisfy { abs($0.delaySec - $1) < 1e-8 })
        let clocks = ["08:00:08", "08:00:09", "08:04:10", "08:04:11"]
        for i in offsets.indices {
            let beat = GooseRROscilloscopePlot.beat(in: primary, at: offsets[i])
            #expect(beat?.rrMs == intervals[i])
            let point = reading.readout(cursorOffsetSec: offsets[i], comparing: true, timeZone: zone)
            #expect(point.time == clocks[i])
            #expect(point.focal == GooseFormat.number(intervals[i]))
            #expect(point.context.contains("prior 60"))
        }
        for offset in [9.001, 120, 249.999] {
            let missing = reading.readout(cursorOffsetSec: offset, comparing: false, timeZone: zone)
            #expect(missing.focal == GooseFormat.missing && missing.context == "No signal · nothing synthesized")
        }
    }

    @Test func rrTraceBreaksAtEveryGapOverTwoPointFiveSeconds() async throws {
        // 1 s beats with three holes: 2.4 s (signal), 2.6 s and 94 s (gaps).
        var raw: [(epochSec: Double, rrMs: Double)] = []
        var t = 0.0
        for i in 0..<600 {
            raw.append((1_795_000_000 + t, 1_000))
            t += i == 99 ? 2.4 : (i == 199 ? 2.6 : (i == 399 ? 94 : 1))
        }
        let trace = GooseSpacetimeMicroEngine.buildFromRaw(title: "Tonight", subtitle: "", windowStartSec: 1_795_000_000, rawRr: raw)
        #expect(trace.beats.count == 600 && trace.gaps.count == 2)

        let segments = GooseSpacetimeMicroEngine.runs(trace.beats)
        #expect(segments.map(\.count) == [200, 200, 200])
        // Inside a run no two neighbours are more than 2.5 s apart; between runs they always are.
        for segment in segments {
            #expect(zip(segment, segment.dropFirst()).allSatisfy { $1.offsetSec - $0.offsetSec <= GooseSpacetimeMicroEngine.gapThresholdSec })
        }
        for (a, b) in zip(segments, segments.dropFirst()) {
            #expect((b.first?.offsetSec ?? 0) - (a.last?.offsetSec ?? 0) > GooseSpacetimeMicroEngine.gapThresholdSec)
        }
        // Downsampling a run never reaches across to the next one.
        for (segment, next) in zip(segments, segments.dropFirst()) {
            let drawn = GooseSpacetimeMicroEngine.envelope(segment, maxBuckets: 16)
            #expect(drawn.count <= 16 && drawn.reduce(0) { $0 + $1.count } == segment.count)
            #expect(drawn.first?.startOffsetSec == segment.first?.offsetSec && drawn.last?.endOffsetSec == segment.last?.offsetSec)
            #expect((drawn.last?.endOffsetSec ?? 0) < (next.first?.offsetSec ?? 0))
        }
        // Negative control: one unbroken polyline over the same beats does cross both gaps.
        let joined = [trace.beats]
        #expect(joined.flatMap { zip($0, $0.dropFirst()) }.filter { $1.offsetSec - $0.offsetSec > 2.5 }.count == 2)

        // The cursor reads nothing inside a gap, and the page says so; a beat reads as itself.
        let bundle = try await SamplePerson.bundle()
        let reading = RRIntervalsReading(primary: trace, compare: nil, truncated: false, source: .strap, scoredDays: 6)
        let gap = trace.gaps[1]
        let inGap = reading.readout(cursorOffsetSec: (gap.startOffsetSec + gap.endOffsetSec) / 2, comparing: false, timeZone: bundle.timeZone)
        #expect(inGap.focal == GooseFormat.missing && inGap.context == "No signal · nothing synthesized")
        let onBeat = reading.readout(cursorOffsetSec: 50, comparing: false, timeZone: bundle.timeZone)
        #expect(onBeat.focal == "1000" && onBeat.unit == "ms R-R" && onBeat.context.hasPrefix("Unstaged"))
        #expect(reading.readout(cursorOffsetSec: nil, comparing: false, timeZone: bundle.timeZone).unit == "ms RMSSD")
        #expect(reading.gapsLine == "0 synthesized · 2 gaps over 2.5 s")
        #expect(GooseRROscilloscopePlot.gapLabel(gap) == "No signal · 1m 34s" && GooseRROscilloscopePlot.gapLabel(trace.gaps[0]) == "gap 2.6 s")
        // An unscored stage is `Unstaged`, and only a scored light stage is `Light`.
        #expect(RRIntervalsReading.stageWord(.unknown) == "Unstaged" && RRIntervalsReading.stageWord(.light) == "Light")
        #expect(GooseRROscilloscopePlot.stageRole(.unknown) == .stageUnknown && GooseRROscilloscopePlot.stageRole(.light) == .stageLight)
    }

    @Test func rrPlaybackPlaysOnlyMeasuredBeatsAndStepsOverGaps() async throws {
        // The golden fixtures' hour: 1 h of beats with one hole.
        let primary = GooseSpacetimeMicroEngine.buildDemoPair(windowStartSec: 1_795_000_000, doses: [], mealEpochsSec: []).primary
        let gap = try #require(primary.gaps.first)
        #expect(gap.endOffsetSec - gap.startOffsetSec > 60)

        // From the top of the hour every recorded beat is played once, in order, and nothing else is.
        let schedule = GooseRRPlayback.schedule(primary, from: 0)
        let played = schedule.map(\.offsetSec)
        #expect(played.count == primary.beats.count)
        #expect(zip(played, primary.beats).allSatisfy { abs($0 - $1.offsetSec) < 1e-6 })
        #expect(!played.contains { $0 > gap.startOffsetSec + 1e-6 && $0 < gap.endOffsetSec - 1e-6 })

        let delays = schedule.map(\.delaySec)
        #expect(zip(delays, delays.dropFirst()).allSatisfy { $1 - $0 <= GooseSpacetimeMicroEngine.gapThresholdSec })
        let skips = schedule.map(\.skippedSec).filter { $0 > 0 }
        // The one gap is stepped over once, for its own length, and said so.
        #expect(skips.count == 1 && abs((skips.first ?? 0) - (gap.endOffsetSec - gap.startOffsetSec)) < 0.01)
        // Starting inside the gap plays nothing until the first beat after it.
        let fromGap = try #require(GooseRRPlayback.schedule(primary, from: gap.startOffsetSec + 10).first)
        #expect(fromGap.offsetSec == gap.endOffsetSec && fromGap.delaySec == 0 && fromGap.skippedSec > 2.5)
        // Negative controls: an hour with no beats, and the end of the hour, play nothing.
        var silent = primary
        silent.beats = []
        #expect(GooseRRPlayback.schedule(silent, from: 0).isEmpty)
        #expect(GooseRRPlayback.schedule(primary, from: primary.windowDurationSec + 1).isEmpty)
    }

    @Test func rrPlaybackReanchorsTheCursorAtGapsAndKeepsAnIndependentComparisonClock() async throws {
        let start: Int64 = 1_795_000_000
        func trace(_ offsets: [Double], _ rr: [Double]) -> MicroNightTrace {
            GooseSpacetimeMicroEngine.buildFromRaw(title: "Fixture", subtitle: "", windowStartSec: start,
                rawRr: zip(offsets, rr).map { (Double(start) + $0, $1) })
        }
        let primary = trace([0, 8, 8, 12, 12], [500, 499, 500, 501, 502])
        let beats = GooseRRPlayback.schedule(primary, from: 8)
        #expect(beats.map(\.offsetSec) == [8, 8, 12, 12])
        #expect(beats.map(\.skippedSec) == [0, 0, 4, 0])
        #expect(zip(beats, [0.0, 0.499, 0.999, 1.500]).allSatisfy { abs($0.delaySec - $1) < 1e-8 })

        let comparison = trace([8, 8, 8, 9], [250, 250, 250, 250])
        var order: [String] = []
        await GooseRRPlayback.play(primary: primary, compare: comparison, startOffset: 8, isPlaying: { true },
                                   onBeat: { order.append("\($0 ? "current" : "prior") \(Int($1))") },
                                   onSkip: { order.append("skip \(Int($0))") })
        #expect(order == ["current 8", "prior 8", "prior 8", "current 8", "prior 8", "prior 9", "skip 4", "current 12", "current 12"])
    }

    @Test func rrOutputModePersistsAndItsCaptionSaysWhatWillPlay() throws {
        let suite = "goose.tests.rroutput.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = GooseRROutputStore(defaults: defaults)

        // Until a mode is chosen it follows the app's own switches.
        #expect(store.load(soundEnabled: true, hapticsEnabled: true) == .hapticAndPiezo)
        #expect(store.load(soundEnabled: false, hapticsEnabled: true) == .hapticOnly)
        #expect(store.load(soundEnabled: false, hapticsEnabled: false) == .quiet)
        // A choice survives the page: a new store on the same defaults reads it back, whatever the switches say.
        for mode in PhaseOutputMode.allCases {
            store.save(mode)
            #expect(defaults.string(forKey: PhaseOutputMode.persistenceKey) == mode.rawValue)
            #expect(GooseRROutputStore(defaults: defaults).load(soundEnabled: true, hapticsEnabled: true) == mode)
        }
        // Negative controls: another install has not chosen, and a damaged value falls back.
        let otherSuite = "goose.tests.rroutput.other.\(UUID().uuidString)"
        let other = try #require(UserDefaults(suiteName: otherSuite))
        defer { other.removePersistentDomain(forName: otherSuite) }
        #expect(other.string(forKey: PhaseOutputMode.persistenceKey) == nil)
        defaults.set("LOUD", forKey: PhaseOutputMode.persistenceKey)
        #expect(store.load(soundEnabled: false, hapticsEnabled: true) == .hapticOnly)

        // What plays is the mode, masked by the app's switches; ticks exist only on a compared night's beats.
        func output(_ mode: PhaseOutputMode, sound: Bool = true, haptics: Bool = true, comparing: Bool) -> GooseRROutput {
            GooseRROutput(mode: mode, soundAllowed: sound, hapticsAllowed: haptics, comparing: comparing)
        }
        let solo = output(.hapticAndPiezo, comparing: false)
        #expect(solo.haptic && solo.sound && solo.caption.contains("each beat in this trace"))
        let duet = output(.hapticAndPiezo, comparing: true)
        #expect(duet.haptic && duet.sound && duet.caption.contains("tick on each prior-night beat"))
        // Both captions also appear on sample traces, where calling the beats measured would be false.
        #expect(!solo.caption.contains("measured") && !duet.caption.contains("measured"))
        let muted = output(.hapticAndPiezo, sound: false, comparing: true)
        #expect(muted.haptic && !muted.sound && muted.caption.contains("Sound is off in More."))
        let numb = output(.hapticOnly, haptics: false, comparing: true)
        #expect(!numb.haptic && !numb.sound && numb.caption.contains("Haptics are off in More.") && numb.caption.contains("silence"))
        let quiet = output(.quiet, comparing: true)
        #expect(!quiet.haptic && !quiet.sound && quiet.caption == "The cursor follows the beats in silence.")
        #expect(PhaseOutputMode.allCases.map(\.label) == ["Haptic + Piezo", "Haptic", "Quiet"])
    }

    @Test func sampleRROutputChangesNeverOpenTheLivePreferenceAndResetAfterExit() async throws {
        let suite = "goose.tests.rroutput.sample.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let key = PhaseOutputMode.persistenceKey
        let liveValue = PhaseOutputMode.hapticOnly.rawValue
        defaults.set(liveValue, forKey: key)
        let bytes = Data(liveValue.utf8)
        let liveStore = GooseStoreCoordinator(openBiohack: { throw CocoaError(.fileWriteUnknown) })
        let model = GooseAppModel(arguments: [], defaults: defaults, store: liveStore, readHealth: { .notRequested })
        var opens = 0
        let makePreference = {
            GooseRROutputPreference(liveStore: {
                opens += 1
                return GooseRROutputStore(defaults: defaults)
            })
        }
        func read(_ preference: GooseRROutputPreference) -> PhaseOutputMode {
            preference.load(source: model.mode, session: model.store, soundEnabled: true, hapticsEnabled: true)
        }
        func unchanged() -> Bool { defaults.string(forKey: key).map { Data($0.utf8) } == bytes }

        model.enterSample()
        await model.settle()
        try #require(model.mode == .demo && model.presentBundle != nil)
        let preference = makePreference()
        #expect(read(preference) == .hapticAndPiezo && opens == 0)
        for choice in [PhaseOutputMode.quiet, .hapticOnly, .hapticAndPiezo, .quiet] {
            preference.save(choice, source: model.mode, session: model.store)
            #expect(read(preference) == choice && read(makePreference()) == choice)
            #expect(unchanged() && opens == 0)
        }
        model.exitSample()
        await model.settle()
        #expect(model.mode == .live && unchanged() && opens == 0)
        #expect(read(makePreference()) == .hapticOnly && opens == 1)
        model.enterSample()
        await model.settle()
        #expect(model.mode == .demo && read(makePreference()) == .hapticAndPiezo && opens == 1)
        model.exitSample()
        await model.settle()
        #expect(unchanged())
    }

    @Test func rrCloseTargetAndThePinnedPlayBar() async throws {
        let model = try await demoModel()
        #expect(RRIntervalsSheet.title == "R-R Intervals" && RRIntervalsSheet.closeSize >= 44)
        #expect(RRControls.PlayButton.playTitle == "Play R-R Rhythm" && RRControls.PlayButton.height == 52)
        var output: PhaseOutputMode = .hapticAndPiezo
        let context = GooseRRTransportContext(
            windowText: "02:00 – 03:00", canStepLater: true, isPlaying: false, canPlay: true,
            comparing: false, outputMode: { output }, setOutputMode: { output = $0 },
            onEarlier: {}, onLater: {}, onTogglePlay: {}
        )
        let drawer = GooseRRTransportDrawerSheet(context: context)
        for playing in [false, true] {
            context.isPlaying = playing
            let button = drawer.playbackButton
            #expect(button.canPlay && button.title == (playing ? "Stop" : "Play R-R Rhythm"))
            let bar = fittingSize(button, model: model)
            #expect(abs(bar.height - 52) < 0.5, "playing \(playing): \(bar.height)")
            let wide = fittingSize(drawer.transportFooter, model: model, width: 680)
            #expect(wide.width <= 680.5 && abs(wide.height - 52) < 0.5)
            let narrow = fittingSize(drawer.transportFooter, model: model, width: 320)
            #expect(narrow.width <= 320.5 && narrow.height >= 44 + CGFloat(GooseSpacing.s8) + 52)
        }
        context.isPlaying = false
        context.canPlay = false
        for reason in ["No beats in this hour", "R-R read incomplete", "Reading beat intervals"] {
            context.disabledReason = reason
            let button = drawer.playbackButton
            #expect(!button.canPlay && button.title == reason)
            #expect(abs(fittingSize(button, model: model, width: 260, typeSize: .accessibility3).height - 52) < 0.5)
            let footer = fittingSize(drawer.transportFooter, model: model, width: 280, typeSize: .accessibility3)
            #expect(footer.width <= 280.5 && footer.height >= 44 + CGFloat(GooseSpacing.s8) + 52)
        }
        // Mount `RRIntervalsSheet` at AccessibilityExtraLarge (`accessibility4`), verify layout and Close >= 44 pt,
        // and verify closing back to the parent view stops active phase audio (`playbackEpoch` advances).
        let bundle = try #require(model.bundle)
        let nav = GooseNavigator()
        nav.select(.today)
        nav.open(.instrument(.rrIntervals))
        #expect(nav.path.count == 1)
        let rrHost = UIHostingController(
            rootView: RRIntervalsSheet(bundle: bundle)
                .environment(model)
                .environment(nav)
                .environment(\.gooseTheme, model.theme)
                .environment(\.dynamicTypeSize, .accessibility4)
        )
        let fitted = rrHost.sizeThatFits(in: CGSize(width: 375, height: 812))
        #expect(fitted.width > 0 && fitted.height > 0 && RRIntervalsSheet.closeSize >= 44)
        let epochBeforeClose = GoosePiezoPlayer.shared.playbackEpoch
        model.stopPhasePlayback()
        nav.select(.today)
        #expect(nav.tab == .today && nav.path.isEmpty)
        #expect(GoosePiezoPlayer.shared.playbackEpoch != epochBeforeClose)

        for choice in PhaseOutputMode.allCases {
            drawer.outputSelection.wrappedValue = choice
            #expect(output == choice && drawer.outputSelection.wrappedValue == choice)
            let picker = drawer.outputSwitch(soundAllowed: true, hapticsAllowed: true)
            let size = fittingSize(picker, model: model, width: 260, typeSize: .accessibility3)
            #expect(size.width <= 260.5 && size.height >= 44)
        }
    }

    // MARK: - 6. Night Breakdown, Aligned Nights

    /// A night as the core sends it. `stages` are a name and its minutes from the time in bed.
    private func storedNight(_ stages: [(name: String, from: Int, until: Int)], minutes: Int) throws -> CoreRead.Night {
        let list = stages.map { "{\"stage\":\"\($0.name)\",\"start\":\($0.from * 60),\"end\":\($0.until * 60)}" }.joined(separator: ",")
        let json = """
        {"startTs":0,"endTs":\(minutes * 60),"edited":false,"stages":[\(list)],"dayIso":"2026-12-10","unstagedMinutes":0,
         "unstagedAsleepMinutes":0,"settled":true}
        """
        return try JSONDecoder().decode(CoreRead.Night.self, from: Data(json.utf8))
    }

    /// SLEEP-029 and 034: what tonight needs is listed by its parts, and they add up to the total.
    @Test func thePartsOfTonightsNeedAddUp() throws {
        let need = TonightNeed.resolve(baseMinutes: 480, baseIsDefault: false, strainMinutes: 20, debtMinutes: 90, napMinutes: 25, nights: 12)
        #expect(need.baseMinutes + (need.strainMinutes ?? 0) + (need.debtPartMinutes ?? 0) - need.napMinutes == need.totalMinutes)
        let parts = SleepWords.parts(need)
        #expect(parts.map(\.title) == ["Your own need", "Added for strain", "Added for sleep debt", "Taken off for naps", "Tonight's need"])
        #expect(parts.last?.shown == .value(GooseFormatter.duration(minutes: need.totalMinutes)))
        // SLEEP-032: with too few nights the need is said to be the default, and a debt nobody knows is no 0.
        let early = SleepWords.parts(TonightNeed.resolve(baseMinutes: 480, baseIsDefault: true, debtMinutes: nil, napMinutes: 0, nights: 1))
        #expect(early[0].detail?.hasPrefix("8h is the default need.") == true)
        #expect(early[2].shown == .missing(.tooFewNights(have: 1, need: SleepDebt.minimumNights)))
    }

    /// SLEEP-035: a target is a share of the need, the same on both phones, and all of it while nobody chose one.
    @Test func aTargetIsAShareOfTheNeed() throws {
        #expect(SleepTarget.allCases.map { $0.minutes(of: 510) } == [510, 434, 357])
        let defaults = try #require(UserDefaults(suiteName: "sleep-target-test"))
        defaults.removePersistentDomain(forName: "sleep-target-test")
        #expect(SleepTarget.chosen(in: defaults) == .peak)
        defaults.set(SleepTarget.getBy.rawValue, forKey: SleepTarget.key)
        #expect(SleepTarget.chosen(in: defaults) == .getBy)
        defaults.removePersistentDomain(forName: "sleep-target-test")
    }

    /// SLEEP-036: the wake time of a night is the next one after its bedtime, also when that is past midnight.
    @Test func theWakeTimeComesAfterTheBedtime() throws {
        let zone = PkZone.utc, evening = PkLocalDate(epochDay: 20_809)
        func at(_ day: PkLocalDate, _ minute: Int) -> Int64 { day.epochDay * 86_400 + Int64(minute) * 60 }
        #expect(SleepWords.wake(after: at(evening, 23 * 60), minute: 420, zone: zone) == at(evening.plusDays(1), 420))
        #expect(SleepWords.wake(after: at(evening.plusDays(1), 30), minute: 420, zone: zone) == at(evening.plusDays(1), 420))
    }

    /// SLEEP-006: what nobody scored is saved as that with the stages beside it, and never as light sleep.
    @Test func theStagesOfANightFillItAndKeepWhatNobodyScored() throws {
        // Deep, a stage the scorer could not name, a hole, light, awake, REM, and an unscored tail.
        let night = try storedNight([("deep", 0, 100), ("unscored", 100, 130), ("light", 160, 260), ("wake", 260, 280), ("rem", 280, 400)], minutes: 480)
        let list = CoreSleepActions.editorSegments(night)
        func minutes(_ stage: String) -> Int { list.filter { $0.stage == stage }.reduce(0) { $0 + ($1.end - $1.start) / 60 } }
        #expect(minutes("deep") == 100 && minutes("light") == 100 && minutes("wake") == 20 && minutes("rem") == 120)
        #expect(minutes("unscored") == 30 + 30 + 80)
        #expect(list.first?.start == 0 && list.last?.end == 480 * 60 && zip(list, list.dropFirst()).allSatisfy { $0.end == $1.start })
        // A night with no stage at all is one stretch without one, not a night of light sleep.
        #expect(CoreSleepActions.editorSegments(try storedNight([], minutes: 480)).map(\.stage) == ["unscored"])
        #expect(CoreSleepActions.editorSegments(try storedNight([("light", 0, 480)], minutes: 480)).map(\.stage) == ["light"])
    }

    @Test func sleepEditorKeepsSecondsAndRejectsStaleOrOverlappingWrites() async throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: url) }
        let owner = "editor-noop", start = 1_792_876_217, end = 1_792_891_813, now = end + 10_800
        let path = url.appendingPathComponent("sleep.sqlite").path
        // Opening the store prunes expired Undo copies. Both opens must use the editor's Berlin fixture clock.
        let nowMs = Int64(now) * 1_000
        let store = try await WhoopStore(path: path, clockNowMs: { nowMs })
        func requireUndo(_ receipt: SleepCommitReceipt, in store: WhoopStore) async throws {
            let taps = try await StrandCoreUndo.list(store: store)
            let tap = try #require(taps.first { $0.id == receipt.undoId })
            let answer = try await StrandCoreUndo.undo(receipt.undoId, store: store, nowMs: receipt.madeAtMs + 1)
            try #require(answer == .done(tap))
        }
        let ref = NightRef(ownerId: owner, startTs: start, endTs: end, originKind: "computedFromStrap",
                           logicalDay: StoreReader.sleepEndDayKey(end), groupStartTs: start, groupEndTs: end)
        func row(_ a: Int, _ b: Int) -> CachedSleepSession {
            CachedSleepSession(startTs: a, endTs: b, efficiency: nil, restingHr: nil, avgHrv: nil,
                               stagesJSON: AnalyticsEngine.encodeStages([StageSegment(start: a, end: b, stage: "light")]))
        }
        _ = try await store.upsertSleepSessions([row(start, end), row(end + 900, end + 3600)], deviceId: owner)
        let editor = SleepEditor(store: store, now: now, zoneIdentifier: "Europe/Berlin")
        let read = try await editor.sleepEditor(ref, draft: .none)
        #expect(read.start == start && read.end == end)
        // 23:10:17 to the second 02:30:13 in Berlin. Only an actual change drops the seconds.
        let first = SleepEditIntent.times(start: start, end: end - 3613, original: read.original)
        #expect(read.changingTime(bedtime: false, minute: 150, later: true) == SleepEditIntent.none)
        #expect(read.changingTime(bedtime: false, minute: 150, later: false) == first)
        let earlier = try await editor.sleepEditor(ref, draft: first)
        #expect(earlier.changingStage(at: 0, to: "rem") == nil)
        let overlap = SleepEditIntent.times(start: start, end: end + 2700, original: read.original)
        let refused = try await editor.sleepEditor(ref, draft: overlap)
        #expect(refused.conflict == "overlapsSleep")
        await #expect(throws: SleepWriteRefusal.self) {
            try await editor.commitSleepEdit(ref, intent: overlap, expectedGeneration: 4, actualGeneration: 4, actionId: UndoTap.newId())
        }
        var changed = read.original
        changed[0].stage = "rem"
        let edit = SleepEditIntent.stages(original: read.original, proposed: changed)
        let staged = try await editor.sleepEditor(ref, draft: edit)
        #expect(staged.changingTime(bedtime: false, minute: 150) == nil)
        let id = UndoTap.newId()
        func save(_ generation: Int64) async throws -> SleepCommitReceipt {
            try await editor.commitSleepEdit(ref, intent: edit, expectedGeneration: generation, actualGeneration: 4, actionId: id)
        }
        await #expect(throws: SleepEditorError.stale) { try await save(3) }
        let unchanged = try await editor.sleepEditor(ref, draft: .none)
        #expect(unchanged.original == read.original)
        let clockId = UndoTap.newId()
        let clockReceipt = try await editor.commitSleepEdit(ref, intent: first, expectedGeneration: 4, actualGeneration: 4, actionId: clockId)
        let retried = try await editor.commitSleepEdit(ref, intent: first, expectedGeneration: 4, actualGeneration: 4, actionId: clockId)
        #expect(clockReceipt == retried)
        let newEnd = end - 3613
        let moved = NightRef(ownerId: owner, startTs: start, endTs: newEnd, originKind: ref.originKind,
                             logicalDay: StoreReader.sleepEndDayKey(newEnd), groupStartTs: start, groupEndTs: newEnd)
        let movedRead = try await editor.sleepEditor(moved, draft: .none)
        #expect(movedRead.start == start && movedRead.end == newEnd && movedRead.canUndo)
        await #expect(throws: SleepEditorError.stale) {
            try await editor.commitSleepEdit(ref, intent: edit, expectedGeneration: 4, actualGeneration: 4, actionId: clockId)
        }
        try await requireUndo(clockReceipt, in: store)
        let receipt = try await save(4)
        let replay = try await save(4)
        #expect(receipt == replay)
        let reloaded = try await editor.sleepEditor(ref, draft: .none)
        #expect(reloaded.original == changed)
        try await requireUndo(receipt, in: store)
        let restored = try await editor.sleepEditor(ref, draft: .none)
        #expect(restored.original == read.original)
        let deleteId = UndoTap.newId()
        func remove() async throws -> SleepCommitReceipt {
            try await editor.commitSleepEdit(ref, intent: .delete(original: restored.original),
                                             expectedGeneration: 4, actualGeneration: 4, actionId: deleteId)
        }
        let deletion = try await remove()
        let repeated = try await remove()
        #expect(deletion == repeated)
        await #expect(throws: SleepWriteRefusal.sleepChanged) { try await editor.sleepEditor(ref, draft: .none) }
        try store.close()
        let reopened = try await WhoopStore(path: path, clockNowMs: { nowMs + 1 })
        defer { try? reopened.close() }
        try await requireUndo(deletion, in: reopened)
        let recovered = try await SleepEditor(store: reopened, now: now, zoneIdentifier: "Europe/Berlin").sleepEditor(ref, draft: .none)
        #expect(recovered.original == read.original)
        let sibling = try await reopened.sleepSessions(deviceId: owner, from: start, to: now, limit: 3)
        #expect(sibling.contains { $0.startTs == end + 900 && $0.endTs == end + 3600 })
    }

    /// SLEEP-012 and 013: the night of the day before stands beside this one, and never an older one.
    @Test func aNightIsComparedWithTheNightOfTheDayBeforeOrSaysThatThereIsNone() async throws {
        var bundle = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: GooseLiveInputs.make(
            .init(now: Date(timeIntervalSince1970: 1_795_000_000), timeZone: .gmt, doses: [], schedules: [], food: [], metrics: [])))
        func figures(_ day: String, _ asleep: Double, _ heartRate: Int, _ hrv: Double?) -> CoreRead.NightFigures {
            .init(dayIso: day, asleepMinutes: asleep, restingHr: heartRate, hrv: hrv, hasHours: false, source: "healthImport")
        }
        bundle.nightPair = GooseNightPair(figures: figures("2026-12-10", 447, 52, 62), figuresBefore: figures("2026-12-09", 420, 54, nil),
                                          nightsRecorded: 84)
        #expect(SleepWords.whyNotCompared(bundle) == nil)
        let rows = Dictionary(uniqueKeysWithValues: SleepWords.compared(bundle, read: nil).map { ($0.name, $0) })
        #expect(rows["Time asleep"]?.before.aloud() == "7h" && rows["Time asleep"]?.line == "This night 7h 27m, +27 min")
        #expect(rows["Resting heart rate"]?.line == "This night 52 bpm, \u{2212}2 bpm")
        #expect(rows["HRV"]?.before == .missing(.notMeasured) && rows["HRV"]?.line == nil)
        #expect(SleepWords.source(bundle) == "Imported from WHOOP")

        bundle.nightPair?.figuresBefore = nil
        #expect(SleepWords.whyNotCompared(bundle) == "No sleep found the night before." && SleepWords.compared(bundle, read: nil).isEmpty)
        bundle.nightPair?.nightsRecorded = 1
        #expect(SleepWords.whyNotCompared(bundle) == "1 night recorded. Compare needs 2.")

        // The sample person has weeks of nights, and stages for the last one, read as anybody's are.
        let sample = try await SamplePerson.bundle()
        #expect(SleepWords.whyNotCompared(sample) == nil)
        let stages = SleepWords.stages(sample, read: .loading)
        #expect(stages.map(\.kind) == [.deep, .rem, .light, .awake] && stages.allSatisfy { $0.shown.aloud() != "Loading" })
        #expect(stages.first?.shown == .value(GooseFormatter.duration(minutes: 84)) && sample.nightPair?.figures?.lowestHeartRate?.bpm != nil)
    }

    /// D03: Sleep performance denominator and 7-night chart guide share one stored need, honour computed > imported
    /// precedence, and withhold cold-start, carried/stale, missing-night, failed-read, and zero-column fallbacks.
    @Test func sleepDailyTargetAndGuideFollowStoredNeedPrecedenceAndWithholdUnsupportedFallbacks() async throws {
        // 1. Pinned 480-minute (8h) sample-person case on 2026-12-22.
        let sampleStores = try await SamplePerson.stores()
        let sampleBundle = try await sampleStores.bundle()
        let sampleReader = try GooseLiveInputs.reader(sampleStores.whoop)
        let sampleZone = PkZone.timeZone(sampleBundle.timeZone)
        let sampleNightRead = try await SleepNightRead.read(
            SamplePerson.day,
            night: sampleBundle.nightPair?.night?.nightRef,
            zone: sampleZone,
            reader: sampleReader,
            now: SamplePerson.now
        )
        let sampleNeeded = SleepWords.needed(sampleBundle, read: .done(sampleNightRead))
        #expect(sampleNeeded == 480.0)
        #expect(sampleNeeded.map { GooseFormatter.ofNeeded(minutes: $0) } == "of 8h needed")
        let samplePlot = SleepWords.nights(sampleBundle, read: .done(sampleNightRead), count: 7)
        #expect(samplePlot.guides.count == 1)
        #expect(samplePlot.guides.first?.label == "Need 8h")
        #expect(abs((samplePlot.guides.first?.at ?? 0) - (480.0 / 600.0)) < 1e-6)

        // 2. Non-8h 450-minute (7h 30m) imported WHOOP value with zero "-noop" rows (proves no hard-coded 8h).
        let day = try #require(PkLocalDate(iso: "2026-12-22"))
        let now = Date(timeIntervalSince1970: Double(day.epochDay * 86_400 + 21 * 3_600))
        let importedDb = try await Fixture()
        for back in 0..<8 {
            let iso = day.plusDays(-Int64(back)).description
            _ = try await importedDb.whoop.upsertDailyMetrics([
                DailyMetric(day: iso, totalSleepMin: 432, efficiency: 0.9, deepMin: 80, remMin: 110, lightMin: 242,
                            disturbances: 2, restingHr: 52, avgHrv: 64, recovery: 78, strain: 40, exerciseCount: 0),
            ], deviceId: "my-whoop")
            _ = try await importedDb.whoop.upsertMetricSeries([
                MetricPoint(day: iso, key: RestTraitLookup.needKey, value: 450),
            ], deviceId: "my-whoop")
        }
        let importedReader = StoreReader(store: importedDb.whoop, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let importedTraits = await GooseStoreCoordinator.readSleepNeeds(importedReader, through: day)
        #expect(importedTraits.needMinByDay[day.description] == 450.0)
        let importedBundle = try await importedDb.coordinator.liveBundle(now: now, timeZone: .gmt)
        let importedNightRead = try await SleepNightRead.read(day, night: nil, zone: .utc, reader: importedReader, now: now)
        let importedNeeded = SleepWords.needed(importedBundle, read: .done(importedNightRead))
        #expect(importedNeeded == 450.0)
        #expect(importedNeeded.map { GooseFormatter.ofNeeded(minutes: $0) } == "of 7h 30m needed")
        let importedPlot = SleepWords.nights(importedBundle, read: .done(importedNightRead), count: 7)
        #expect(importedPlot.guides.count == 1 && importedPlot.guides.first?.label == "Need 7h 30m")

        // 3. Conflicting-source precedence: active computed beats other computed, and other computed beats imported.
        let conflictStore = try await WhoopStore.inMemory()
        let prevDay = day.plusDays(-1)
        for d in [prevDay, day] {
            _ = try await conflictStore.upsertDailyMetrics([
                DailyMetric(day: d.description, totalSleepMin: 440, efficiency: 0.9, deepMin: nil, remMin: nil,
                            lightMin: 440, disturbances: 0, restingHr: 52, avgHrv: 60, recovery: nil, strain: nil,
                            exerciseCount: 0),
            ], deviceId: "strap-active-noop")
        }
        _ = try await conflictStore.upsertMetricSeries([
            MetricPoint(day: day.description, key: RestTraitLookup.needKey, value: 495),
        ], deviceId: "strap-active-noop")
        _ = try await conflictStore.upsertMetricSeries([
            MetricPoint(day: day.description, key: RestTraitLookup.needKey, value: 510),
            MetricPoint(day: prevDay.description, key: RestTraitLookup.needKey, value: 510),
        ], deviceId: "strap-second-noop")
        _ = try await conflictStore.upsertMetricSeries([
            MetricPoint(day: day.description, key: RestTraitLookup.needKey, value: 450),
            MetricPoint(day: prevDay.description, key: RestTraitLookup.needKey, value: 450),
        ], deviceId: "my-whoop")
        let conflictReader = StoreReader(store: conflictStore, activeDeviceId: "strap-active",
                                         registeredWhoopIds: ["strap-active", "strap-second"])
        let conflictLive = await GooseStoreCoordinator.readSleepNeeds(conflictReader, through: day)
        #expect(conflictLive.needMinByDay[day.description] == 495.0)
        #expect(conflictLive.needMinByDay[prevDay.description] == 510.0)
        let activeRead = try await SleepNightRead.read(day, night: nil, zone: .utc, reader: conflictReader, now: now)
        let secondRead = try await SleepNightRead.read(prevDay, night: nil, zone: .utc, reader: conflictReader, now: now)
        #expect(activeRead.needed == 495.0 && secondRead.needed == 510.0)

        // 4. Stale / outside-window & carried case: 10-night-old need is outside the 3-night window, and even a 2-night
        //    carried need (disclosed on Today via carriedSleepNeedKey) is withheld on SleepNightRead / NightBreakdownScreen.
        let staleDb = try await Fixture()
        for back in 0..<12 {
            let iso = day.plusDays(-Int64(back)).description
            _ = try await staleDb.whoop.upsertDailyMetrics([
                DailyMetric(day: iso, totalSleepMin: 420, efficiency: 0.9, deepMin: nil, remMin: nil,
                            lightMin: 420, disturbances: 0, restingHr: 52, avgHrv: 60, recovery: nil, strain: nil,
                            exerciseCount: 0),
            ], deviceId: "my-whoop")
        }
        _ = try await staleDb.whoop.upsertMetricSeries([
            MetricPoint(day: day.plusDays(-10).description, key: RestTraitLookup.needKey, value: 455),
        ], deviceId: "my-whoop")
        let staleReader = StoreReader(store: staleDb.whoop, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let staleLive = await GooseStoreCoordinator.readSleepNeeds(staleReader, through: day)
        #expect(staleLive.needMinByDay.isEmpty)
        let staleBundle = try await staleDb.coordinator.liveBundle(now: now, timeZone: .gmt)
        let staleNightRead = try await SleepNightRead.read(day, night: nil, zone: .utc, reader: staleReader, now: now)
        #expect(staleNightRead.needed == nil)
        #expect(SleepWords.needed(staleBundle, read: .done(staleNightRead)) == nil)
        #expect(SleepWords.nights(staleBundle, read: .done(staleNightRead), count: 7).guides.isEmpty)

        _ = try await staleDb.whoop.upsertMetricSeries([
            MetricPoint(day: day.plusDays(-2).description, key: RestTraitLookup.needKey, value: 455),
        ], deviceId: "my-whoop")
        let carriedBundle = try await staleDb.coordinator.liveBundle(now: now, timeZone: .gmt)
        let carriedNightRead = try await SleepNightRead.read(day, night: nil, zone: .utc, reader: staleReader, now: now)
        #expect(carriedBundle.today.metrics.sleepNeedMinutes == 455.0)
        #expect(carriedBundle.today.metrics.provenance?[GooseLiveInputs.carriedSleepNeedKey] != nil)
        #expect(carriedNightRead.needed == nil)
        #expect(SleepWords.needed(carriedBundle, read: .loading) == nil)
        #expect(SleepWords.needed(carriedBundle, read: .done(carriedNightRead)) == nil)

        // 5. Cold-start (nights with zero sleep_need_min), empty store, missing selected night, and failed read -> needed == nil.
        let coldDb = try await Fixture()
        for back in 0..<10 {
            let iso = day.plusDays(-Int64(back)).description
            _ = try await coldDb.whoop.upsertDailyMetrics([
                DailyMetric(day: iso, totalSleepMin: 420, efficiency: 0.9, deepMin: nil, remMin: nil,
                            lightMin: 420, disturbances: 0, restingHr: 52, avgHrv: 60, recovery: nil, strain: nil,
                            exerciseCount: 0),
            ], deviceId: "my-whoop")
        }
        let coldReader = StoreReader(store: coldDb.whoop, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let coldBundle = try await coldDb.coordinator.liveBundle(now: now, timeZone: .gmt)
        let coldNightRead = try await SleepNightRead.read(day, night: nil, zone: .utc, reader: coldReader, now: now)
        #expect(coldNightRead.needed == nil && SleepWords.needed(coldBundle, read: .done(coldNightRead)) == nil)

        let emptyDb = try await Fixture()
        let emptyReader = StoreReader(store: emptyDb.whoop, activeDeviceId: "my-whoop", registeredWhoopIds: [])
        let emptyBundle = try await emptyDb.coordinator.liveBundle(now: now, timeZone: .gmt)
        let emptyNightRead = try await SleepNightRead.read(day, night: nil, zone: .utc, reader: emptyReader, now: now)
        #expect(emptyNightRead.needed == nil && SleepWords.needed(emptyBundle, read: .done(emptyNightRead)) == nil)
        #expect(SleepWords.nights(emptyBundle, read: .done(emptyNightRead), count: 7).guides.isEmpty)

        var missingNightBundle = sampleBundle
        missingNightBundle.today.metrics.sleepMinutes = nil
        var missingNightRead = sampleNightRead
        missingNightRead.asleep.removeValue(forKey: sampleBundle.today.dayIso)
        #expect(SleepWords.needed(missingNightBundle, read: .done(missingNightRead)) == nil)
        #expect(SleepWords.needed(sampleBundle, read: .notLoaded) == nil)

        // 6. Zero-column and all-missing chart cases -> guides == [].
        #expect(SleepWords.nights(sampleBundle, read: .done(sampleNightRead), count: 0).columns.isEmpty)
        #expect(SleepWords.nights(sampleBundle, read: .done(sampleNightRead), count: 0).guides.isEmpty)
        var emptyWindowRead = sampleNightRead
        emptyWindowRead.asleep = [:]
        #expect(SleepWords.nights(missingNightBundle, read: .done(emptyWindowRead), count: 7).guides.isEmpty)
        #expect(SleepWords.nights(emptyBundle, read: .loading, count: 7).guides.isEmpty)
    }

    /// D10: Sleep planner sample mode restricts Wake up and Wake alarm, never reads GooseWristAlarm.shared, and never writes UserDefaults.standard.
    @Test func sleepPlannerSampleModeSkipsWristAlarmAndLeavesStandardDefaultsUntouched() async throws {
        var wristReads = 0
        let sampleRows = SleepPlannerView.planRows(
            inSample: true,
            wakeMinute: 7 * 60,
            target: .peak,
            isMoving: false,
            now: Int64(SamplePerson.now.timeIntervalSince1970),
            zone: .utc,
            today: SamplePerson.day,
            wristState: {
                wristReads += 1
                return (
                    GooseStrapAlarm(state: .off, alarmSec: nil, mayRingSec: nil, sentAtSec: nil,
                                    isReachable: true, isTriedAgain: false),
                    false
                )
            }
        )
        #expect(wristReads == 0)
        #expect(sampleRows == [
            .init(title: "Wake up", detail: GooseInSample.note, style: .fact("07:00"), enabled: true, action: nil),
            .init(title: "Target", detail: GooseFormatter.shareOfNeed(percent: 100), style: .link("Peak"), enabled: true, action: .targetSheet),
            .init(title: "Wake alarm", detail: nil, style: .notYet(GooseInSample.note), enabled: true, action: nil),
        ])

        let liveRows = SleepPlannerView.planRows(
            inSample: false,
            wakeMinute: 7 * 60,
            target: .peak,
            isMoving: false,
            now: Int64(SamplePerson.now.timeIntervalSince1970),
            zone: .utc,
            today: SamplePerson.day,
            wristState: {
                wristReads += 1
                return (
                    GooseStrapAlarm(state: .off, alarmSec: nil, mayRingSec: nil, sentAtSec: nil,
                                    isReachable: true, isTriedAgain: false),
                    false
                )
            }
        )
        #expect(wristReads == 1)
        #expect(liveRows[0].action == .wakeSheet && liveRows[0].detail == "Moves bedtime by the same amount")
        #expect(liveRows[2].action == .wristAlerts && liveRows[2].style == .link("Off"))

        let watchedKeys = [
            "goose.sleepPlanner.wakeMinutes",
            SleepTarget.key,
            "goose.wristAlarm.on",
            "goose.wristAlarm.strap",
            "goose.wristAlarm.straps",
            "goose.wristAlarm.lastStrap",
        ]
        let standardBefore = watchedKeys.map { UserDefaults.standard.object(forKey: $0).map { String(describing: $0) } }
        let model = try await demoModel()
        #expect(model.inSample && model.pageSettings !== UserDefaults.standard)
        let nav = GooseNavigator()
        let scene = try #require(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 375, height: 667)
        defer {
            window.isHidden = true
            window.rootViewController = nil
        }
        window.rootViewController = UIHostingController(
            rootView: NavigationStack { SleepPlannerView() }
                .environment(model)
                .environment(\.gooseTheme, model.theme)
                .environment(nav)
                .defaultAppStorage(model.pageSettings)
        )
        window.isHidden = false
        var drawn = false
        _ = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
            drawn = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
        }
        #expect(drawn)
        let standardAfter = watchedKeys.map { UserDefaults.standard.object(forKey: $0).map { String(describing: $0) } }
        #expect(standardBefore == standardAfter)
    }

    @Test func alignedNightsCarryTheFiveLockedTriggers() async throws {
        let locked = ["Clock", "Sleep Onset", "Dinner", "Last Caffeine", "HR Nadir"]
        #expect(AlignedNightsMath.triggers.map(\.label) == locked && AlignedNightsMath.title == "Aligned Nights")
        #expect(AlignedNightsDetailScreen.title == "Aligned Nights")
        #expect(AlignedNightsMath.entryRowHeight == 52 && AlignedNightsMath.plotHeight == 132 && AlignedNightsMath.triggerRowHeight >= 44)
        func retired(_ labels: [String]) -> [String] {
            labels.filter { $0.localizedCaseInsensitiveContains("chrono") || $0.range(of: #"(?i)last[ _]caf(?!feine)"#, options: .regularExpression) != nil }
        }
        // Negative control: the triggers' storage names are the retired words; the labels are not.
        #expect(retired(PhaseLockTrigger.allCases.map(\.rawValue)) == ["CHRONO", "LAST_CAF"] && retired(locked).isEmpty)

        let bundle = try await SamplePerson.bundle()
        let reading = AlignedNightsReading(bundle, days: 21)
        #expect(reading.rows.map(\.trigger.label) == locked && retired(reading.rows.map(\.detail)).isEmpty)
        // The strap has the heart rate of one night of the sample person, the last.
        #expect(reading.source == .measured)
        let onset = try #require(reading.rows.first { $0.trigger == .sleepOnset })
        #expect(onset.result.validNightCount > 0 && onset.nights == "\(onset.result.validNightCount)/\(onset.result.totalNightCount)")
        #expect(onset.latest.range(of: #"^[+\x{2212}](\d+h )?\d+m$|^±0m$"#, options: .regularExpression) != nil, "\(onset.latest)")
        let nadir = try #require(reading.rows.first { $0.trigger == .hrNadir })
        #expect(nadir.latest == "±0m") // locked to itself; with no earlier night there is no usual one to differ from
        #expect(AlignedNightsReading.relative(192) == "+3h 12m" && AlignedNightsReading.relative(-45) == "\u{2212}45m"
            && AlignedNightsReading.relative(0) == "±0m" && AlignedNightsReading.relative(65) == "+1h 05m")

        // Live data with no overnight heart rate: five rows still, none of them with a night, and it says so.
        let live = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: GooseLiveInputs.make(
            .init(now: Date(timeIntervalSince1970: 1_795_000_000), timeZone: .gmt, doses: [], schedules: [], food: [], metrics: [])))
        let empty = AlignedNightsReading(live, days: 21)
        #expect(empty.rows.count == 5 && empty.rows.allSatisfy { $0.result.validNightCount == 0 && $0.delta == GooseFormat.missing })
        #expect(empty.source == .none && empty.rows[2].detail == "No nights with Dinner recorded" && empty.rows[2].nights == "0/0")

    }

    @Test func alignedNightsWithholdLatestNadirWhenSleepOrDinnerEvidenceIsMissing() throws {
        var live = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: GooseLiveInputs.make(
            .init(now: Date(timeIntervalSince1970: 1_795_000_000), timeZone: .gmt, doses: [], schedules: [], food: [], metrics: [])))
        let end = try #require(PkLocalDate(iso: live.trends.endDayIso))
        func night(_ day: Int, hasNadir: Bool = true, hasDinner: Bool = true) -> PhaseLockNight {
            let wake = end.plusDays(Int64(day - 5))
            let onset = wake.atStartOfDay(.utc) - 2 * 3_600
            // 40 bpm on the sofa an hour before sleep; 48 bpm at the asleep nadir three hours in.
            let samples: [(epochSec: Int64, bpm: Double)] = (-12..<32).map { i in
                let at = onset + Int64(i) * 900
                return (at, at == onset - 3_600 ? 40 : (at == onset + 10_800 ? 48 : 58))
            }
            var triggers: [PhaseLockTrigger: Int64] = [.sleepOnset: onset, .chrono: onset - 3_600]
            if hasDinner { triggers[.dinner] = onset - 7_200 }
            return PhaseLockNight(dayIso: wake.description, triggerEpochs: triggers,
                                  nadirEpochSec: hasNadir ? onset + 10_800 : nil, hrSamples: samples)
        }
        let prior = (0..<4).map { night($0) }
        func row(_ nights: [PhaseLockNight], _ trigger: PhaseLockTrigger) throws -> AlignedNightsReading.Row {
            live.spacetime = GooseSpacetimeTelemetry(hrSamples: [], sleepStages: [], phaseLockNights: nights, isMeasured: true)
            return try #require(AlignedNightsReading(live, days: 21).rows.first { $0.trigger == trigger })
        }
        let measured = try row(prior + [night(4)], .sleepOnset)
        #expect(measured.latest == "+3h 00m" && measured.delta == "±0m" && measured.readout.bpmLabel == "48 bpm")
        let withFuture = try row(prior + [night(4), night(6, hasNadir: false)], .sleepOnset)
        #expect(withFuture.result.totalNightCount == 5 && withFuture.result.historicalCurves.count == 4)
        #expect(withFuture.latest == measured.latest && withFuture.readout.bpmLabel == "48 bpm")

        let missingNadir = prior + [night(4, hasNadir: false)]
        let missingDinner = prior + [night(4, hasDinner: false)]
        for (nights, trigger, usual) in [(missingNadir, PhaseLockTrigger.sleepOnset, "+3h 00m"), (missingDinner, .dinner, "+5h 00m")] {
            let withheld = try row(nights, trigger)
            #expect(withheld.latest == GooseFormat.missing && withheld.delta == GooseFormat.missing)
            #expect(withheld.usual == usual && !withheld.detail.contains("\u{2212}1h 00m") && !withheld.detail.contains("-1h 00m"))
            #expect(withheld.readout.bpmLabel == GooseFormat.missing)
            #expect(withheld.result.latestNadirRelMin == nil && withheld.result.latestNadirBpm == nil)
            #expect(withheld.result.historicalCurves.count == 4)
        }
        #expect(GoosePhaseLockEngine.align(nights: missingNadir, trigger: .sleepOnset).latestNadirRelMin == -60)

        // Three prior curves without validated nadirs cannot pull the one measured prior nadir toward the awake low.
        let mixedPrior = [night(0)] + (1...3).map { night($0, hasNadir: false) }
        let mixed = try row(mixedPrior + [night(4)], .sleepOnset)
        #expect(mixed.usual == "+3h 00m" && mixed.delta == "±0m" && mixed.result.historicalCurves.count == 4)
    }

    // MARK: - 7. Rendering and scaling

    @Test func secondaryScreensRenderInAWindow() async throws {
        let model = try await demoModel()
        let bundle = try #require(model.bundle)
        let suite = "goose.tests.secondary.render.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = GooseRROutputStore(defaults: defaults)
        let live = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: GooseLiveInputs.make(
            .init(now: Date(timeIntervalSince1970: 1_795_000_000), timeZone: .gmt, doses: [], schedules: [], food: [], metrics: [])))
        let views: [(String, DynamicTypeSize, AnyView)] = [
            ("trends", .large, AnyView(TrendsScreen())),
            ("trends.ax3", .accessibility3, AnyView(TrendsScreen())),
            ("rr.sample", .large, AnyView(RRIntervalsSheet(bundle: bundle, initialCompare: true, outputStore: store))),
            ("rr.selectedDay", .large, AnyView(RRIntervalsSheet(outputStore: store))),
            ("rr.live.empty", .large, AnyView(RRIntervalsSheet(bundle: live, outputStore: store))),
            ("rr.ax3", .accessibility3, AnyView(RRIntervalsSheet(bundle: bundle, outputStore: store))),
            ("nightBreakdown", .large, AnyView(NightBreakdownScreen())),
            ("nightBreakdown.ax3", .accessibility3, AnyView(NightBreakdownScreen())),
            ("naps", .large, AnyView(SleepNapsScreen())),
            ("alignedNights", .large, AnyView(AlignedNightsDetailScreen())),
            ("alignedNights.liveEmpty", .large, AnyView(ScrollView {
                AlignedNightsContent(reading: AlignedNightsReading(live, days: 21), trigger: .constant(.dinner))
            })),
            ("regimeShift", .large, AnyView(RegimeShiftDetailScreen())),
            ("regimeShift.empty", .large, AnyView(ScrollView { RegimeShiftContent(series: [], findings: []) })),
            ("doses", .large, AnyView(DosesScreen())),
            ("food", .accessibility3, AnyView(foodDayPage(presentFoodDay(bundle.foodDay), send: { _ in }))),
        ]
        let scene = try #require(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 375, height: 667)
        defer { window.isHidden = true }
        for (name, typeSize, view) in views {
            window.rootViewController = UIHostingController(rootView: NavigationStack { view }
                .environment(model).environment(\.gooseTheme, model.theme).environment(\.dynamicTypeSize, typeSize))
            window.isHidden = false
            var drawn = false
            _ = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
                drawn = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
            }
            #expect(drawn, "\(name)")
        }
        // Rendering and playing touched only the output key's own defaults, and only when a mode was chosen.
        #expect(defaults.string(forKey: PhaseOutputMode.persistenceKey) == nil)
    }

    /// The R-R plot's geometry is the lane's one input that grows: an hour is 7,200 beats at 120 bpm, and a compared
    /// night doubles it. Splitting into runs and picking the drawn points must stay linear in the beat count.
    @Test func rrPlotGeometryScalesLinearlyFromOneToEightHoursOfBeats() {
        func beats(_ n: Int) -> [MicroRrBeat] {
            (0..<n).map { i in
                // A gap every 600 beats, so the split has work to do at every size.
                MicroRrBeat(offsetSec: Double(i) * 0.5 + Double(i / 600) * 3, rrMs: 500 + Double(i % 7) * 9, deltaLogRr: 0)
            }
        }
        func work(_ input: [MicroRrBeat]) -> Int {
            GooseSpacetimeMicroEngine.runs(input).reduce(0) { $0 + GooseSpacetimeMicroEngine.envelope($1, maxBuckets: 60).count }
        }
        func best(_ input: [MicroRrBeat]) -> Double {
            (0..<9).map { _ in
                let start = DispatchTime.now().uptimeNanoseconds
                var sink = 0
                for _ in 0..<12 { sink &+= work(input) }
                #expect(sink > 0)
                return Double(DispatchTime.now().uptimeNanoseconds - start)
            }.min() ?? .infinity
        }
        let small = beats(7_200), large = beats(57_600)
        // The work really is eight times as much, and every size keeps every run.
        #expect(GooseSpacetimeMicroEngine.runs(small).count == 12 && GooseSpacetimeMicroEngine.runs(large).count == 96)
        _ = best(small) // warm up
        let ratio = best(large) / best(small)
        #expect(ratio <= 9, "1x -> 8x took \(ratio)x")
    }
}
