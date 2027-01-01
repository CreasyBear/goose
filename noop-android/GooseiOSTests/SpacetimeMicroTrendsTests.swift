import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI
import Testing
import UIKit
@testable import GooseiOS

/// Lane C1 contracts: Screen `s2` (1h Micro Oscilloscope Contact Print gap handling, honest live unrecorded R-R state,
/// and Phase Engine audio/haptic safety) and Screen `s3` (21d/90d Phase Lock trigger switching, honest validity footer,
/// and non-overlapping relative-hour axis labels).
struct SpacetimeMicroTrendsTests {
    // MARK: - Screen s2: Contact Print Gap Handling & Live Honesty

    @Test func microContactPrintReportsSignalAndCleanNoSignalInsideGap() throws {
        // The golden fixtures' hour and the one it is compared with, from 02:00 UTC. No store holds beats like these.
        let traces = GooseSpacetimeMicroEngine.buildDemoPair(windowStartSec: 1_795_140_000)
        let primary = traces.primary, compare = traces.compare
        #expect(primary.isDemo && compare.isDemo)
        #expect(!primary.gaps.isEmpty)

        // Valid beat region (`02:24:12` = 1,452 s into 02:00–03:00 UTC)
        let validCp = GooseSpacetimeMicroEngine.contactPrint(primary: primary, compare: compare, offsetSec: 1_452)
        #expect(!validCp.isNoSignalGap)
        let validDisplay = GooseRRPresentation.formatContactPrint(validCp, isDemo: primary.isDemo, timeZone: .gmt)
        #expect(validDisplay.clockText == "02:24:12")
        #expect(!validDisplay.isNoSignal)
        #expect(validDisplay.primaryHrText.hasSuffix("bpm"))
        #expect(validDisplay.primaryRmssdText.hasSuffix("ms"))
        #expect(validDisplay.compareHrText?.contains("(") == true)
        #expect(validDisplay.compareRmssdText?.contains("(") == true)
        #expect(validDisplay.compareClearanceText?.contains("ALC") == true)

        // Carbon Paper OFF omits comparison deltas cleanly
        let soloCp = GooseSpacetimeMicroEngine.contactPrint(primary: primary, compare: nil, offsetSec: 1_452)
        let soloDisplay = GooseRRPresentation.formatContactPrint(soloCp, isDemo: primary.isDemo, timeZone: .gmt)
        #expect(soloDisplay.compareHrText == nil && soloDisplay.compareRmssdText == nil && soloDisplay.compareClearanceText == nil)

        // Inside the genuine `MicroSignalGap` (`2,760...2,850 s` -> `02:46:40` = 2,800 s)
        let gap = try #require(primary.gaps.first)
        let midGapOffset = (gap.startOffsetSec + gap.endOffsetSec) * 0.5
        let gapCp = GooseSpacetimeMicroEngine.contactPrint(primary: primary, compare: compare, offsetSec: midGapOffset)
        #expect(gapCp.isNoSignalGap)
        #expect(gapCp.primaryHrBpm == nil && gapCp.primaryRmssdMs == nil)

        let gapDisplay = GooseRRPresentation.formatContactPrint(gapCp, isDemo: primary.isDemo, timeZone: .gmt)
        #expect(gapDisplay.isNoSignal)
        #expect(gapDisplay.stageBadge == "no signal")
        #expect(gapDisplay.primaryHrText == "no signal")
        #expect(gapDisplay.primaryRmssdText == "no signal")
    }

    @Test func liveModeMicroSheetNeverSynthesizesFakeRrBeats() throws {
        let now = Date(timeIntervalSince1970: 1_795_000_000)
        let caf = GooseDoseRecord(id: "caf1", compoundId: "caffeine", amount: 160, unit: .mg,
                                  takenAtEpochSec: Int64(now.timeIntervalSince1970) - 7_200)
        let inputs = GooseLiveInputs.make(.init(now: now, timeZone: .gmt, doses: [caf], schedules: [], food: [], metrics: []))
        let liveBundle = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: inputs)

        let traces = GooseRRPresentation.makeTraces(bundle: liveBundle)
        #expect(!traces.primary.isDemo)
        #expect(traces.primary.beats.isEmpty)
        #expect(traces.compare == nil)
        #expect(traces.primary.gaps == [MicroSignalGap(startOffsetSec: 0, endOffsetSec: 3_600)])

        let cp = GooseSpacetimeMicroEngine.contactPrint(primary: traces.primary, compare: nil, offsetSec: 900)
        let display = GooseRRPresentation.formatContactPrint(cp, isDemo: false, timeZone: .gmt)
        #expect(display.isNoSignal && display.primaryHrText == "no signal" && display.primaryRmssdText == "no signal")

        // Live Phase Lock with no measured overnight HR must stay honestly empty (never fabricate 21 synthetic waves)
        let livePhase = AlignedNightsMath.compute(
            trends: liveBundle.trends,
            days: 21,
            today: liveBundle.today,
            inputs: liveBundle.inputs.today,
            timeZone: .gmt,
            measuredNights: [],
            mode: .live,
            trigger: .sleepOnset
        )
        #expect(livePhase.validNightCount == 0 && livePhase.historicalCurves.isEmpty && !livePhase.isSummaryAnchor)
    }

    // MARK: - Screen s3: Phase Lock Trigger Switching & Honest Footer

    @Test func phaseLockSwitchesTriggersAndFormatsHonestReadouts() async throws {
        let bundle = try await SamplePerson.bundle()
        var resultsByTrigger: [PhaseLockTrigger: PhaseLockResult] = [:]

        for trigger in PhaseLockTrigger.allCases {
            let result = AlignedNightsMath.compute(
                trends: bundle.trends,
                days: 21,
                today: bundle.today,
                inputs: bundle.inputs.today,
                timeZone: bundle.timeZone,
                trigger: trigger
            )
            #expect(result.trigger == trigger)
            #expect(result.isSummaryAnchor)
            #expect(result.latestCurve.count == PhaseLockResult.binCount)
            #expect(result.validNightCount <= result.totalNightCount)

            let footer = AlignedNightsMath.validityFooter(result)
            #expect(footer.contains("locked to \(trigger.label)"))
            #expect(footer.contains("\(result.validNightCount)/\(result.totalNightCount) valid"))
            #expect(footer.contains("daily anchors"))
            resultsByTrigger[trigger] = result
        }

        let sleepLock = try #require(resultsByTrigger[.sleepOnset])
        let nadirLock = try #require(resultsByTrigger[.hrNadir])
        let cafLock = try #require(resultsByTrigger[.lastCaffeine])

        #expect(sleepLock.validNightCount > 0)
        // Locking directly to HR Nadir collapses every night's nadir onto t' = 0 (delta == 0 -> ±0m, never -0m)
        #expect(nadirLock.latestNadirRelMin == 0 && nadirLock.nadirDeltaMin == 0)
        let zeroReadout = AlignedNightsMath.nadirReadout(nadirLock)
        #expect(zeroReadout.deltaLabel == "±0m" && zeroReadout.isZero)

        // Sleep Onset vs Last Caffeine produce distinct circadian alignments
        #expect(sleepLock.latestNadirRelMin != cafLock.latestNadirRelMin || sleepLock.validNightCount != cafLock.validNightCount)

        // Fix #3: clean non-overlapping relative-hour axis ticks (-2h omitted)
        #expect(AlignedNightsMath.labeledAxisHours.map(\.label) == ["-3h", "0", "+2h", "+4h", "+6h", "+8h"])
    }

    // MARK: - Phase Engine Audio / Haptic Safety

    @MainActor
    @Test func piezoPlayerPhaseBeatPreservesPatchesAndSwallowsSimulatorLimits() async throws {
        // The 8 procedural patches stay untouched for golden 160-waveform parity
        #expect(GoosePiezoPatch.allCases.count == 8)

        let primaryTap = GoosePiezoPlayer.phaseBeatHaptic(isPrimary: true)
        #expect(abs(primaryTap.intensity - 0.72) < 1e-5 && abs(primaryTap.sharpness - 0.18) < 1e-5)

        let compareTap = GoosePiezoPlayer.phaseBeatHaptic(isPrimary: false)
        #expect(abs(compareTap.intensity - 0.45) < 1e-5 && abs(compareTap.sharpness - 0.85) < 1e-5)

        // Simulator / headless audio & haptics calls never trap or throw
        for isPrimary in [true, false] {
            for sound in [true, false] {
                for haptics in [true, false] {
                    await GoosePiezoPlayer.shared.playPhaseBeat(
                        isPrimary: isPrimary,
                        soundEnabled: sound,
                        hapticsEnabled: haptics
                    )
                }
            }
        }
        await GoosePiezoPlayer.shared.stopAll()

        let suite = "goose.tests.phasebeat.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = GooseAppModel(arguments: [GooseAppModel.demoLaunchArgument], defaults: defaults)
        model.playPhaseBeat(isPrimary: true, soundEnabled: true, hapticsEnabled: true)
        model.playPhaseBeat(isPrimary: false, soundEnabled: true, hapticsEnabled: true)
        model.playPhaseBeat(isPrimary: false, soundEnabled: false, hapticsEnabled: false)
    }

    // MARK: - Window Hierarchy Render Smoke Proof (s2 & s3)

    @MainActor
    @Test func microOscilloscopeAndPhaseLockTrendsRenderInWindow() async throws {
        let suite = "goose.tests.spacetime.render.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = SamplePerson.model(defaults: defaults)
        await model.start()
        await model.settle()
        let sampleBundle = try #require(model.bundle)

        let emptyLiveInputs = GooseLiveInputs.make(.init(now: Date(timeIntervalSince1970: 1_795_000_000),
                                                         timeZone: .gmt, doses: [], schedules: [], food: [], metrics: []))
        let emptyLiveBundle = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: emptyLiveInputs)

        let views: [(String, AnyView)] = [
            ("s2.sample", AnyView(RRIntervalsSheet(bundle: sampleBundle, initialCompare: true))),
            ("s2.live.empty", AnyView(RRIntervalsSheet(bundle: emptyLiveBundle, initialCompare: false))),
            ("s3.trends.phaseLock", AnyView(TrendsScreen())),
        ]

        let scene = try #require(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 393, height: 852)
        defer { window.isHidden = true }

        for (name, view) in views {
            window.rootViewController = UIHostingController(
                rootView: NavigationStack { view }
                    .environment(model)
                    .environment(\.gooseTheme, model.theme)
            )
            window.isHidden = false
            var drawn = false
            _ = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
                drawn = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
            }
            #expect(drawn, "\(name)")
        }
    }

    /// The R-R plot's clock labels and window text use the one shared `HH:mm`: zero-padded, 24-hour, on the zone's
    /// wall clock (UTC 23:05 is 08:05 in Tokyo).
    @Test func theRRPlotClockIsTheSharedClock() throws {
        let tokyo = try #require(TimeZone(identifier: "Asia/Tokyo"))
        let epoch: Int64 = 1_796_799_600 + 16 * 3_600 + 5 * 60   // Wed 9 Dec 2026, 23:05 UTC
        #expect(GooseRROscilloscopePlot.clockHHMM(epoch, timeZone: .gmt) == "23:05")
        #expect(GooseRROscilloscopePlot.clockHHMM(epoch, timeZone: tokyo) == "08:05")
        #expect(GooseRROscilloscopePlot.clockHHMM(epoch, timeZone: tokyo)
                == GooseAccessibilityFormat.clock(Date(timeIntervalSince1970: TimeInterval(epoch)), timeZone: tokyo))
    }
}
