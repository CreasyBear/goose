import Foundation
import GooseAppState
import GooseBiohack
import Testing

struct SpacetimeEnginesTests {
    @Test func onlyRecordedBoundariesOfAGapHaveSignal() throws {
        let start: Int64 = 1_797_897_600
        let readings: [(Double, Double)] = [(8, 1010), (9, 990), (250, 1010), (251, 990)]
        var trace = GooseSpacetimeMicroEngine.buildFromRaw(title: "Sample", subtitle: "", windowStartSec: start,
            rawRr: readings.map { (Double(start) + $0.0, $0.1) })
        let gap = try #require(trace.gaps.first)
        #expect(gap.endOffsetSec - gap.startOffsetSec == 241)
        // The live reader also marks a missing prefix and suffix, with no beats at the hour limits.
        trace.gaps.insert(.init(startOffsetSec: 0, endOffsetSec: 8), at: 0)
        trace.gaps.append(.init(startOffsetSec: 251, endOffsetSec: 3600))
        for (offset, _) in readings {
            let point = GooseSpacetimeMicroEngine.contactPrint(primary: trace, compare: nil, offsetSec: offset)
            #expect(!point.isNoSignalGap)
            #expect(point.primaryHrBpm != nil)
        }
        for offset in [0.0, 7.999, 9.001, 120, 249.999, 251.001, 3600] {
            let point = GooseSpacetimeMicroEngine.contactPrint(primary: trace, compare: nil, offsetSec: offset)
            #expect(point.isNoSignalGap)
            #expect(point.primaryHrBpm == nil && point.primaryRmssdMs == nil)
        }
    }

    @Test func microEnginePreservesSignalGapsAndNeverInterpolates() {
        let start: Int64 = 1_763_604_000 // 02:00 UTC
        // 10 beats at 1000 ms, then a 15-second gap, then 10 beats at 900 ms
        var raw: [(Double, Double)] = []
        for i in 0..<10 { raw.append((Double(start) + Double(i), 1000 + Double(i % 2 == 0 ? 40 : -40))) }
        for i in 0..<10 { raw.append((Double(start) + 25.0 + Double(i) * 0.9, 900)) }

        let trace = GooseSpacetimeMicroEngine.buildFromRaw(title: "Test", subtitle: "Raw", windowStartSec: start, rawRr: raw)
        #expect(trace.gaps.count == 1)
        #expect(trace.gaps[0].startOffsetSec == 9.0)
        #expect(trace.gaps[0].endOffsetSec == 25.0)
        #expect(trace.summaryRmssdMs != nil)

        // Contact Print inside gap must report isNoSignalGap = true and nil HR/RMSSD
        let insideGap = GooseSpacetimeMicroEngine.contactPrint(primary: trace, compare: nil, offsetSec: 17.0)
        #expect(insideGap.isNoSignalGap == true)
        #expect(insideGap.primaryHrBpm == nil)
        #expect(insideGap.primaryRmssdMs == nil)

        // Contact Print inside valid beats reports finite HR & RMSSD
        let valid = GooseSpacetimeMicroEngine.contactPrint(primary: trace, compare: nil, offsetSec: 4.0)
        #expect(valid.isNoSignalGap == false)
        #expect(valid.primaryHrBpm != nil)
        #expect((valid.primaryRmssdMs ?? 0) > 20)
    }

    @Test func demoPairProducesHonestGapAndPhaseEngineSchedule() {
        let start: Int64 = 1_763_604_000
        let pair = GooseSpacetimeMicroEngine.buildDemoPair(windowStartSec: start)
        #expect(pair.primary.isDemo == true)
        #expect(pair.compare.isDemo == true)
        #expect(!pair.primary.gaps.isEmpty)
        #expect((pair.primary.summaryRmssdMs ?? 0) > (pair.compare.summaryRmssdMs ?? 0))

        let sched = GooseSpacetimeMicroEngine.phaseEngineSchedule(
            primary: pair.primary,
            compare: pair.compare,
            startOffsetSec: 1_200,
            durationSec: 6.0
        )
        #expect(sched.contains { $0.isPrimary })
        #expect(sched.contains { !$0.isPrimary })
        // First two events align at delay 0 (both traces start synchronized, then flam apart)
        #expect(sched.first?.delaySec == 0)
        // Chronological ordering invariant
        for i in 1..<sched.count {
            #expect(sched[i].delaySec >= sched[i - 1].delaySec)
        }
    }

    @Test func phaseLockLabelsAndCodableValuesMatchTheContract() throws {
        let triggers = PhaseLockTrigger.allCases
        #expect(triggers.map(\.label) == ["Clock", "Sleep Onset", "Dinner", "Last Caffeine", "HR Nadir"])
        let stored = Data(#"["CHRONO","SLEEP_ONSET","DINNER","LAST_CAF","HR_NADIR"]"#.utf8)
        #expect(try JSONDecoder().decode([PhaseLockTrigger].self, from: stored) == triggers)
        #expect(try JSONEncoder().encode(triggers) == stored)
    }

    @Test func phaseLockAlignsByTriggerAndComputesNadirDelta() {
        let baseEpoch: Int64 = 1_763_600_000
        func makeNight(day: String, onsetOffsetMin: Int, nadirAfterOnsetMin: Int, minBpm: Double) -> PhaseLockNight {
            let onset = baseEpoch + Int64(onsetOffsetMin * 60)
            let nadir = onset + Int64(nadirAfterOnsetMin * 60)
            var samples: [(Int64, Double)] = []
            for m in stride(from: -180, through: 480, by: 15) {
                let t = onset + Int64(m * 60)
                let dist = abs(Double(t - nadir) / 3_600.0)
                samples.append((t, minBpm + dist * 3.5))
            }
            return PhaseLockNight(
                dayIso: day,
                triggerEpochs: [.sleepOnset: onset, .chrono: baseEpoch],
                restingHrBpm: minBpm,
                nadirEpochSec: nadir,
                hrSamples: samples
            )
        }

        // 5 historical nights reach nadir at +210 min after sleep onset; latest reaches nadir at +255 min (+45m late)
        var nights = (1...5).map { i in makeNight(day: "2026-11-0\(i)", onsetOffsetMin: i * 10, nadirAfterOnsetMin: 210, minBpm: 50) }
        nights.append(makeNight(day: "2026-11-06", onsetOffsetMin: 20, nadirAfterOnsetMin: 255, minBpm: 54))

        let res = GoosePhaseLockEngine.align(nights: nights, trigger: .sleepOnset)
        #expect(res.validNightCount == 6)
        #expect(res.historicalCurves.count == 5)
        #expect(res.medianNadirRelMin == 210)
        #expect(res.latestNadirRelMin == 255)
        #expect(res.nadirDeltaMin == 45)
        #expect(res.latestNadirBpm == 54)
    }
}
