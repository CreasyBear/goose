import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI
import Testing
@testable import GooseiOS

/// The display primitives:
/// - `5×7` Dot-Matrix Numeral Engine (`CoreMatrix`), descending comma hook vs `.`, accessibility semantics, and
///   `1x -> 8x` `O(n)` scaling.
/// - Stepped Cool-Obsidian surfaces, hairline rim, scrubbing (`instrumentNeedle`/`Index`/`Gap`), oxygen,
///   `GooseCompoundTints` slot resolution, and macro roles across Standard, Pure OLED, and High Contrast, plus
///   `GooseAppPrefs` numeral-style persistence.
/// - `GooseEdgeLitMetrics`, `GooseHeroStageSpec`, and `GooseSlavaRulerMath` (`>= 48 pt` vertical pull-down `0.25×` gear).
/// - `GooseAlignedNightsVisualDomain` (`40–85 bpm` display-only clamp), `RRAutonomicFacts` (`1x -> 8x` full-trace stats),
///   and the shares of a night's stages.
struct GooseDisplayPrimitivesTests {

    // MARK: - 1. 5×7 Dot-Matrix Numeral Engine & Comma Hook

    @Test func dotMatrixRendersAllSupportedGlyphsAndRejectsNonMatrixStrings() throws {
        let supported = ["14:28", "86", "1,837", "2,149", "1,225", "+45", "-15", "47.5", "7h 48m", "98%", "2/4"]
        for sample in supported {
            let layout = try #require(CoreMatrix.layout(sample, pitch: 4), "expected \(sample) to render in dot-matrix")
            #expect(abs(layout.pitch - 4.0) < 1e-6)
            #expect(layout.size.width > 0 && layout.size.height >= 28 && !layout.dots.isEmpty)
        }

        // Negative controls: empty, whitespace-only, the em-dash missing marker, words and unit letters the matrix lacks
        // are rejected cleanly, so `GooseNumeral` falls back (and `GooseHeroNumeral` splits the unit letters off).
        for unsupported in ["", "   ", "—", "Pending", "No signal", "84 ms", "2.4 mg", "142 bpm"] {
            #expect(CoreMatrix.layout(unsupported, pitch: 4) == nil, "expected \(unsupported) to fall back")
        }
        #expect(CoreMatrix.layout("86", pitch: 0) == nil)
        #expect(CoreMatrix.layout("86", pitch: -12) == nil)
    }

    @Test func dotMatrixCommaIsADescendingHookDistinctFromPeriod() throws {
        // Grouped thousands ("1,837") vs decimal ("1.837"): the comma is a hook that hangs a dot below the baseline row
        // (row 7), and the decimal point is one dot twice as wide as the others, so neither reads as the other.
        let pitch: CGFloat = 4
        let grouped = try #require(CoreMatrix.layout("1,837", pitch: pitch))
        let decimal = try #require(CoreMatrix.layout("1.837", pitch: pitch))
        #expect(grouped.points.isEmpty && decimal.points.count == 1)
        let descender = 7.5 * pitch
        #expect(grouped.dots.contains { abs($0.y - descender) < 1e-6 })
        #expect(!decimal.dots.contains { abs($0.y - descender) < 1e-6 })
    }

    @Test func dotMatrixNumeralSpeaksTheCallersWordsElseValueAndUnit() {
        #expect(GooseDotMatrixNumeralView.spokenText(text: "86", semanticText: nil, unitForSemantics: "%") == "86 %")
        #expect(GooseDotMatrixNumeralView.spokenText(text: "14:28", semanticText: nil, unitForSemantics: nil) == "14:28")
        #expect(GooseDotMatrixNumeralView.spokenText(text: "86", semanticText: "Recovery 86 percent", unitForSemantics: "%")
                == "Recovery 86 percent")
    }

    @Test func dotMatrixLayoutScalesLinearlyFrom1xTo8x() throws {
        let input1x = String(repeating: "1,837:42", count: 2)   // 16 chars
        let input8x = String(repeating: "1,837:42", count: 16)  // 128 chars
        let clock = ContinuousClock()

        // Warmup
        for _ in 0..<6 {
            _ = CoreMatrix.layout(input1x, pitch: 4)
            _ = CoreMatrix.layout(input8x, pitch: 4)
        }

        func medianDuration(_ block: () -> Int) -> Duration {
            var samples: [Duration] = []
            for _ in 0..<9 {
                var sink = 0
                let elapsed = clock.measure {
                    for _ in 0..<80 { sink &+= block() }
                }
                if sink > 0 { samples.append(elapsed) }
            }
            samples.sort()
            return samples[samples.count / 2]
        }

        let d1 = medianDuration { CoreMatrix.layout(input1x, pitch: 4)?.dots.count ?? 0 }
        let d8 = medianDuration { CoreMatrix.layout(input8x, pitch: 4)?.dots.count ?? 0 }
        let ns1 = max(Double(d1.components.attoseconds) / 1e9 + Double(d1.components.seconds) * 1e9, 1)
        let ns8 = Double(d8.components.attoseconds) / 1e9 + Double(d8.components.seconds) * 1e9
        let ratio = ns8 / ns1
        #expect(ratio <= 12.0, "dot-matrix layout scaled super-linearly: 8x/1x = \(ratio)")
    }

    // MARK: - 2. Stepped Cool-Obsidian Theme & Numeral Preference Persistence

    @Test func steppedObsidianAndSignalRolesResolveAcrossStandardPureOledAndHighContrast() {
        let standard = GooseSwiftUITheme(pureOled: false, highContrast: false)
        let oled = GooseSwiftUITheme(pureOled: true, highContrast: false)
        let highContrast = GooseSwiftUITheme(pureOled: false, highContrast: true)

        func luma(_ rgba: RGBA8) -> Int { Int(rgba.red) + Int(rgba.green) + Int(rgba.blue) }

        // Stepped surface luminance ramp holds strictly in both Standard and Pure OLED:
        // void < surfaceInstrument < surfaceSlab < surfaceElevated
        for palette in [standard.roles, oled.roles] {
            #expect(luma(palette.surfaceVoid) < luma(palette.surfaceInstrument))
            #expect(luma(palette.surfaceInstrument) < luma(palette.surfaceSlab))
            #expect(luma(palette.surfaceSlab) < luma(palette.surfaceElevated))
        }
        // Pure OLED drops void to true black while keeping elevated surfaces stepped above it.
        #expect(luma(oled.roles.surfaceVoid) == 0 && oled.roles.surfaceVoid.alpha == 255)
        #expect(luma(oled.roles.surfaceInstrument) > 0 && luma(oled.roles.surfaceSlab) > luma(oled.roles.surfaceInstrument))

        // Pure OLED strengthens the 1 px hairline rim and dock rim against true black;
        // High Contrast elevates tertiary and dock-inactive text contrast.
        #expect(oled.roles.surfaceHairlineRim.alpha > standard.roles.surfaceHairlineRim.alpha)
        #expect(oled.roles.borderDock.alpha > standard.roles.borderDock.alpha)
        #expect(luma(highContrast.roles.contentTertiary) > luma(standard.roles.contentTertiary))
        #expect(luma(highContrast.roles.contentDockInactive) > luma(standard.roles.contentDockInactive))

        // Scrubbing, oxygen, and macro roles are distinct and opaque; compound tints resolve by assigned place via
        // `GooseCompoundTints` across Standard, Pure OLED, and High Contrast without name-based colour shims.
        let requiredRoles: [GooseColorRole] = [
            .instrumentNeedle, .instrumentIndex, .instrumentGap,
            .signalOxygen, .signalMacroProtein, .signalMacroCarbs, .signalMacroFat, .signalMacroFiber,
        ]
        for theme in [standard, oled, highContrast] {
            for role in requiredRoles {
                #expect(theme.roles[role].alpha == 255, "\(role)")
            }
        }

        let places = GooseCompoundPlaces.withoutStore([
            "alpha_gpc", "caffeine", "l_theanine", "melatonin_ir", "tirzepatide", "magnesium_glycinate",
        ])
        #expect(places == ["alpha_gpc": 0, "caffeine": 1, "l_theanine": 2, "melatonin_ir": 3, "tirzepatide_sc": 4])
        #expect(places["magnesium_glycinate"] == nil)

        let slots = GooseCompoundPalette.slots(places, palette: GooseCompoundTints.displayPalette)
        let caffeineTint = GooseCompoundTints.tint("caffeine", slots: slots)
        let lTheanineTint = GooseCompoundTints.tint("l_theanine", slots: slots)
        let theanineExplicitTint = GooseCompoundTints.tint("theanine", slots: ["theanine": 2])
        let theanineUnplacedTint = GooseCompoundTints.tint("theanine", slots: slots)
        let tirzepatideTint = GooseCompoundTints.tint("tirzepatide", slots: slots)
        let magnesiumTint = GooseCompoundTints.tint("magnesium_glycinate", slots: slots)
        let unknownTint = GooseCompoundTints.tint("unknown_compound", slots: slots)

        #expect(caffeineTint == GooseCompoundTints.tint(slot: 1) && caffeineTint.compoundSlot == 1)
        #expect(lTheanineTint == GooseCompoundTints.tint(slot: 2) && theanineExplicitTint == lTheanineTint)
        #expect(theanineUnplacedTint == GooseCompoundTints.unplaced && theanineUnplacedTint.compoundSlot == nil)
        #expect(tirzepatideTint == GooseCompoundTints.tint("tirzepatide_sc", slots: slots) && tirzepatideTint.compoundSlot == 4)
        #expect(magnesiumTint == GooseCompoundTints.unplaced && magnesiumTint.role == .textTertiary)
        #expect(unknownTint == GooseCompoundTints.unplaced && GooseCompoundTints.wash(unknownTint) == nil)
        #expect(GooseCompoundTints.core21(unknownTint) == .inkTertiary)

        for theme in [standard, oled, highContrast] {
            let palette = theme.roles.compoundPalette
            #expect(palette.count == GooseCompoundTints.paletteSize && Set(palette).count == 4)
            for slot in 0..<4 {
                #expect(palette[slot].alpha == 255)
                for other in (slot + 1)..<4 {
                    #expect(GooseCompoundPalette.distance(palette[slot], palette[other]) >= GooseCompoundPalette.minColorDistance)
                }
            }
            #expect(theme.compoundRGBA(slot: caffeineTint.compoundSlot) == palette[1])
            #expect(theme.compoundRGBA(slot: lTheanineTint.compoundSlot) == palette[2])
            #expect(theme.compoundRGBA(slot: tirzepatideTint.compoundSlot) == palette[4])
            #expect(theme.compoundRGBA(slot: magnesiumTint.compoundSlot) == nil)
            #expect(theme.compoundRGBA(slot: unknownTint.compoundSlot) == nil)
            #expect(theme.color(caffeineTint) == Color(goose: palette[1]))
            #expect(theme.color(lTheanineTint) == Color(goose: palette[2]))
            #expect(theme.color(tirzepatideTint) == Color(goose: palette[4]))
            #expect(theme.color(magnesiumTint) == theme.color(.textTertiary))
            #expect(theme.color(unknownTint) == theme.color(.textTertiary))
        }

        // Reject missing or ambiguous marks: wrapped hue slots (0 and 4) keep distinct marks (`.place(0)` vs `.place(4)`),
        // non-kinetic compounds get `.noCurve`, and unlogged or unknown compounds get `.neverLogged`.
        func resolvedMark(_ id: String) -> GooseMark {
            guard let spec = PkCompoundCatalog.findByIdOrAlias(id) else { return .neverLogged }
            guard GooseCompoundPlaces.hasCurve(spec) else { return .noCurve }
            return places[spec.id].map(GooseMark.place) ?? .neverLogged
        }
        let placedMarks = ["alpha_gpc", "caffeine", "l_theanine", "melatonin_ir", "tirzepatide"].map(resolvedMark)
        #expect(placedMarks.allSatisfy(\.isDrawn) && Set(placedMarks).count == 5)
        #expect(resolvedMark("alpha_gpc") != resolvedMark("tirzepatide"))
        #expect(resolvedMark("magnesium_glycinate") == .noCurve && resolvedMark("magnesium_glycinate").isDrawn)
        #expect(resolvedMark("semaglutide_sc") == .neverLogged && !resolvedMark("semaglutide_sc").isDrawn)
        #expect(resolvedMark("unknown_compound") == .neverLogged && !resolvedMark("unknown_compound").isDrawn)
    }

    @Test @MainActor func numeralStyleDefaultsToDotMatrixPersistsInLiveModeAndNeverWritesInSample() async throws {
        let suite = "goose.tests.numeralStyle.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        // Cold launch defaults to dotMatrix without writing the key to UserDefaults.
        let model = GooseAppModel(arguments: ["Goose"], defaults: defaults, readHealth: { .notRequested })
        #expect(model.prefs.numeralStyle == .dotMatrix && !model.prefs.tabularNumerals)
        #expect(defaults.object(forKey: "goose.prefs.tabular_numerals") == nil)

        // Flipping in live mode persists and survives reload.
        model.prefs.tabularNumerals = true
        #expect(model.prefs.numeralStyle == .tabular)
        #expect(defaults.bool(forKey: "goose.prefs.tabular_numerals") == true)
        #expect(GooseAppModel(arguments: ["Goose"], defaults: defaults, readHealth: { .notRequested }).prefs.numeralStyle == .tabular)

        // Launch flag forces tabular numerals without mutating stored UserDefaults when unset.
        let suite2 = "goose.tests.numeralStyle.flag.\(UUID().uuidString)"
        let defaults2 = try #require(UserDefaults(suiteName: suite2))
        defer { defaults2.removePersistentDomain(forName: suite2) }
        let flagged = GooseAppModel(
            arguments: ["Goose", GooseAppModel.tabularNumeralsLaunchArgument],
            defaults: defaults2,
            readHealth: { .notRequested }
        )
        #expect(flagged.prefs.numeralStyle == .tabular)
        #expect(defaults2.object(forKey: "goose.prefs.tabular_numerals") == nil)
    }

    // MARK: - 3. Edge-Lit Slava Metrics, Hero Stage Spec, & Dual-Edge Tick Ruler Math

    @MainActor @Test func core14ScaleSpecAndHeroStageFollowProportions() {
        #expect(GooseCore14.GooseScreen<EmptyView, EmptyView, EmptyView, EmptyView>.heroMinimum(usable: 852) >= GooseSpacing.coreHeroMin)
        #expect(GooseCore14.GooseScreen<EmptyView, EmptyView, EmptyView, EmptyView>.heroMinimum(usable: 667) >= GooseSpacing.coreHeroMin)
    }

    @Test func core14PillRulerGearsFineStepDownToQuarter() {
        let coarse = ScaleSpec(mode: .pillRuler, min: 0, max: 400, value: 100, step: 40, fine: false,
                               action: CoreAction("scale", "Scale"))
        let fine = ScaleSpec(mode: .pillRuler, min: 0, max: 400, value: 100, step: 40, fine: true,
                             action: CoreAction("scale", "Scale"))
        #expect(coarse.quantum == 40)
        #expect(fine.quantum == 10)
        #expect(coarse.advanced(from: 100, steps: 2) == 180)
        #expect(fine.advanced(from: 100, steps: 1) == 110)
        // Negative control: steps clamp cleanly to range bounds.
        #expect(coarse.advanced(from: 30, steps: -2) == 0)
        #expect(coarse.advanced(from: 390, steps: 2) == 400)
    }

    // MARK: - 4. Aligned Nights Visual Clamp, R-R Full-Trace Autonomic Facts, & Sleep Hypnogram

    @Test func alignedNightsClampsVisualDomainTo40Through85WithoutMutatingEngineResult() {
        var result = GoosePhaseLockEngine.align(nights: [], trigger: .sleepOnset)
        result.validNightCount = 2
        result.totalNightCount = 2
        result.historicalCurves = [[112, 74, 58, 51, 63]]
        result.latestCurve = [108, 68, 49, 47, 38]
        result.latestNadirBpm = 47
        result.latestNadirRelMin = 175
        result.medianNadirRelMin = 160
        result.nadirDeltaMin = 15
        let snapshotBefore = result

        let domain = GooseAlignedNightsVisualDomain.resolve(result)
        #expect(domain.minBpm == 40 && domain.maxBpm == 85)
        #expect(domain.exceedsUpper && domain.exceedsLower)
        #expect(domain.clamp(112) == 85 && domain.clamp(38) == 40 && domain.clamp(47) == 47)
        // Proof that display-only clamping NEVER mutates PhaseLockResult curves or nadir statistics.
        #expect(result == snapshotBefore)

        // Negative control: normal asleep curves inside [44, 72] set neither exceedance flag.
        var calm = snapshotBefore
        calm.historicalCurves = [[72, 60, 52, 48, 55]]
        calm.latestCurve = [68, 58, 50, 47, 54]
        let calmDomain = GooseAlignedNightsVisualDomain.resolve(calm)
        #expect(!calmDomain.exceedsUpper && !calmDomain.exceedsLower)
    }

    @Test func rrAutonomicFactsComputeFullTraceStatsAndScaleLinearlyFrom900To7200Beats() {
        let startSec: Int64 = 1_795_000_000
        func makeTrace(beatCount: Int, rmssd: Double) -> MicroNightTrace {
            let dur = 3600.0
            let step = dur / Double(max(beatCount, 1))
            var beats: [MicroRrBeat] = []
            beats.reserveCapacity(beatCount)
            for i in 0..<beatCount {
                let offset = Double(i) * step
                // Deterministic alternation between 1000 ms (60 bpm) and 1200 ms (50 bpm), mean = 1100 ms
                let rr = (i % 2 == 0) ? 1000.0 : 1200.0
                beats.append(MicroRrBeat(offsetSec: offset, rrMs: rr, deltaLogRr: 0))
            }
            let epochs: [MicroSleepEpoch] = [
                MicroSleepEpoch(offsetSec: 0, durationSec: 1800, stage: .deep),
                MicroSleepEpoch(offsetSec: 1800, durationSec: 900, stage: .rem),
                MicroSleepEpoch(offsetSec: 2700, durationSec: 900, stage: .light),
            ]
            return MicroNightTrace(
                title: "Tonight",
                subtitle: "",
                windowStartSec: startSec,
                windowDurationSec: dur,
                beats: beats,
                gaps: [MicroSignalGap(startOffsetSec: 1200, endOffsetSec: 1500)],
                epochs: epochs,
                hrPerMin: [],
                clearance: nil,
                summaryRmssdMs: rmssd,
                isDemo: false
            )
        }

        let primary = makeTrace(beatCount: 900, rmssd: 54)
        let prior = makeTrace(beatCount: 900, rmssd: 41)
        let facts = RRAutonomicFacts(primary: primary, compare: prior, comparing: true)
        #expect(facts.meanRrText == "1,100 ms")
        #expect(facts.rmssdTitle == "RMSSD vs prior" && facts.rmssdText == "54 / 41 ms")
        #expect(facts.hrRangeText == "50 – 60 bpm")
        #expect(facts.deepRemShareText == "50% / 25%")
        #expect(facts.gapsText == "1 · 5m 00s")

        // Negative control: empty trace reports missing values and 0.0% coverage, never NaN or synthetic zeros.
        let emptyTrace = MicroNightTrace(
            title: "Empty",
            subtitle: "",
            windowStartSec: startSec,
            windowDurationSec: 3600,
            beats: [],
            gaps: [],
            epochs: [],
            hrPerMin: [],
            clearance: nil,
            summaryRmssdMs: nil,
            isDemo: false
        )
        let emptyFacts = RRAutonomicFacts(primary: emptyTrace, compare: nil, comparing: false)
        #expect(emptyFacts.meanRrText == "—" && emptyFacts.hrRangeText == "—" && emptyFacts.coverageText == "0.0%")

        // 1x (900 beats) -> 8x (7,200 beats) linear O(n) scaling check
        let trace8x = makeTrace(beatCount: 7_200, rmssd: 54)
        let clock = ContinuousClock()
        for _ in 0..<4 {
            _ = RRAutonomicFacts(primary: primary, compare: prior, comparing: true)
            _ = RRAutonomicFacts(primary: trace8x, compare: prior, comparing: true)
        }
        func median(_ run: () -> Int) -> Duration {
            var samples: [Duration] = []
            for _ in 0..<7 {
                var acc = 0
                let d = clock.measure {
                    for _ in 0..<25 { acc &+= run() }
                }
                if acc > 0 { samples.append(d) }
            }
            samples.sort()
            return samples[samples.count / 2]
        }
        let d1 = median { RRAutonomicFacts(primary: primary, compare: prior, comparing: true).meanRrText.count }
        let d8 = median { RRAutonomicFacts(primary: trace8x, compare: prior, comparing: true).meanRrText.count }
        let ns1 = max(Double(d1.components.attoseconds) / 1e9 + Double(d1.components.seconds) * 1e9, 1)
        let ns8 = Double(d8.components.attoseconds) / 1e9 + Double(d8.components.seconds) * 1e9
        #expect(ns8 / ns1 <= 12.0, "RRAutonomicFacts scaled super-linearly: \(ns8 / ns1)")
    }

    /// SLEEP-004: every share is of the time in bed, so the four of them add up to all of it.
    @Test func theStagesOfANightAreSharesOfTheTimeInBed() {
        // 486 minutes in bed.
        let shares = [18.0, 144, 226, 98].map { GooseFormatter.stage(minutes: $0, ofNight: 486, usual: "") }
        #expect(shares == ["4% of night. ", "30% of night. ", "47% of night. ", "20% of night. "])
    }

    // MARK: - 5. Additional Ideal Future v2 Domain & Control Contracts

    @Test func trendsPersonalBandUsesIqrFromFourPointsAndResistsOutliers() {
        // 5 sorted samples [50, 54, 58, 62, 140]: Q1 = 54, Q3 = 62 (outlier 140 does not blow up the band).
        let withOutlier: [Float] = [58, 140, 50, 62, 54]
        let iqr = TrendsScreen.personalBand(withOutlier)
        #expect(abs(iqr.low - 54.0) < 1e-6 && abs(iqr.high - 62.0) < 1e-6)

        // Negative control: mean + 1 SD on the same samples exceeds 100 because of the single outlier.
        let mean = withOutlier.reduce(0.0) { $0 + Double($1) } / Double(withOutlier.count)
        let sd = (withOutlier.reduce(0.0) { $0 + pow(Double($1) - mean, 2) } / Double(withOutlier.count)).squareRoot()
        #expect(mean + sd > 100 && iqr.high < 65)

        // Fewer than 4 samples falls back to mean ± 1 SD cleanly.
        let sparse: [Float] = [50, 70]
        let fallback = TrendsScreen.personalBand(sparse)
        #expect(abs(fallback.low - 50.0) < 1e-6 && abs(fallback.high - 70.0) < 1e-6)
    }

    @Test func trendsBoundLabelConvertsSleepMinutesToWholeHoursAndFormatsOtherLanesDirectly() {
        #expect(TrendsScreen.boundLabel(540, .sleep) == "9")
        #expect(TrendsScreen.boundLabel(360, .sleep) == "6")
        #expect(TrendsScreen.boundLabel(92, .recovery) == "92")
        #expect(TrendsScreen.boundLabel(95, .hrv) == "95")
        #expect(TrendsScreen.boundLabel(48, .restingHr) == "48")
        #expect(TrendsScreen.boundLabel(98, .spo2) == "98")
    }

    @Test func core14ScaleSpecQuantizesNaNAndExtremeInputsSafely() {
        let scale = ScaleSpec(mode: .pillRuler, min: 25, max: 400, value: 100, step: 40, fine: false,
                              action: CoreAction("scale", "Scale"))
        #expect(scale.quantized(.nan) == 25)
        #expect(scale.advanced(from: 400, steps: .max) == 400)
        #expect(scale.advanced(from: 25, steps: .min) == 25)
    }
}
