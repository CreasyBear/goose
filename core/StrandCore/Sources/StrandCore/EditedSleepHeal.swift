import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// Explicit restaging of user-selected windows; background analysis reads locked edits without rewriting them.
package enum EditedSleepHeal {
    /// Which stager and refinement re-stage a window; both are Lab switches the wearer can flip.
    package struct Staging: Sendable, Equatable {
        package var method: SleepStager.Method
        package var motionAwareWake: Bool
        package init(method: SleepStager.Method, motionAwareWake: Bool) {
            self.method = method; self.motionAwareWake = motionAwareWake
        }
        /// The value stored after a heal; a change re-stages every edited night once.
        package var signature: String { "sleepMethod=\(method.rawValue)|motionAwareWake=\(motionAwareWake ? 1 : 0)" }
    }

    /// The stages the readings give for these hours. Nil when the half-open window has fewer than 20 distinct usable gravity
    /// seconds or less than half its elapsed time on a cell with admitted gravity or HR. Throws when they cannot be read.
    package static func measuredStages(store: WhoopStore, deviceId: String, start: Int, end: Int,
                                      staging: Staging) async throws -> String? {
        guard end > start else { return nil }
        let lo = start - 3_600, hi = end + 3_600
        let grav = try await store.gravitySamples(deviceId: deviceId, from: lo, to: hi, limit: Int.max)
        let goodGravity = Set(grav.lazy.filter {
            $0.ts >= start && $0.ts < end && $0.x.isFinite && $0.y.isFinite && $0.z.isFinite
                && ($0.x != 0 || $0.y != 0 || $0.z != 0)
        }.map(\.ts))
        guard goodGravity.count >= 20 else { return nil }
        let hr = try await store.hrSamples(deviceId: deviceId, from: lo, to: hi, limit: Int.max)
        var cells = Set(goodGravity.map { ($0 - start) / 30 })
        for h in hr where h.ts >= start && h.ts < end && (25...240).contains(h.bpm) {
            cells.insert((h.ts - start) / 30)
        }
        let scorableSeconds = cells.reduce(0) { $0 + min(30, end - start - $1 * 30) }
        guard 2 * scorableSeconds >= end - start else { return nil }
        let rr = try await store.rrIntervals(deviceId: deviceId, from: lo, to: hi, limit: Int.max)
        // Same provenance refusal as the nightly scan: an Oura ring's respiration rows are its own per-window
        // rate, not the ~1 Hz raw waveform this stager reads (`OuraRespScale.forScoring`).
        let resp = OuraRespScale.forScoring(
            try await store.respSamples(deviceId: deviceId, from: lo, to: hi, limit: Int.max),
            deviceId: deviceId)
        let steps = staging.motionAwareWake
            ? try await store.stepSamples(deviceId: deviceId, from: lo, to: hi, limit: Int.max) : []
        let refine = staging.motionAwareWake
        let segs = await Task.detached(priority: .utility) {
            let staged = SleepStagerV2.stageSession(start: start, end: end, grav: grav, hr: hr, rr: rr, resp: resp)
            return WakeMotionRefinement.apply(staged, grav: grav, steps: steps, enabled: refine)
        }.value
        return AnalyticsEngine.encodeStages(segs)
    }

    /// Asleep and awake for a nap that the user gave, from the readings alone. Nil when the strap has none for it. A half
    /// minute that no reading covers is "unscored".
    package static func napStages(store: WhoopStore, deviceId: String, start: Int, end: Int) async throws -> String? {
        guard let nap = try await twoClassNap(store: store, deviceId: deviceId, start: start, end: end), nap.hasReadings
        else { return nil }
        // With a waking heart rate to compare with, `twoClass` leaves out what was not measured. Without one, stillness
        // alone says "asleep", and it takes a half minute without movement data for a still one.
        guard nap.staged.anchorBpm == nil else { return AnalyticsEngine.encodeStages(nap.staged.segments) }
        let cell = SleepNapStaging.epochS
        let measured = Set(nap.gravitySeconds.filter { nap.gravitySeconds.contains($0 + 1) && ($0 + 1 - start) % cell != 0 }
            .map { ($0 - start) / cell })
        var stages: [StageSegment] = []
        for from in stride(from: start, to: end, by: cell) {
            let said = nap.staged.segments.first { $0.start <= from && from < $0.end }?.stage
            let stage = measured.contains((from - start) / cell) ? said ?? "unscored" : "unscored"
            if stages.last?.stage == stage {
                stages[stages.count - 1].end = min(end, from + cell)
            } else {
                stages.append(StageSegment(start: from, end: min(end, from + cell), stage: stage))
            }
        }
        return AnalyticsEngine.encodeStages(stages)
    }

    private struct Nap {
        let staged: SleepNapStaging.Result
        /// Seconds with usable movement data.
        let gravitySeconds: Set<Int>
        let hasReadings: Bool
    }

    /// Reads four hours before the nap too, for the heart rate awake.
    private static func twoClassNap(store: WhoopStore, deviceId: String, start: Int, end: Int) async throws -> Nap? {
        guard end > start else { return nil }
        let gravity = try await store.gravitySamples(deviceId: deviceId, from: start, to: end, limit: Int.max)
        let hr = try await store.hrSamples(deviceId: deviceId, from: start - 14_400, to: end + 300, limit: Int.max)
        let seconds = Set(gravity.lazy.filter {
            $0.ts >= start && $0.ts < end && $0.x.isFinite && $0.y.isFinite && $0.z.isFinite
                && ($0.x != 0 || $0.y != 0 || $0.z != 0)
        }.map(\.ts))
        let hasHeartRate = hr.contains { $0.ts >= start && $0.ts < end && (25...240).contains($0.bpm) }
        return Nap(staged: SleepNapStaging.twoClass(start: start, end: end, gravity: gravity, hr: hr, allowNoRawFallback: true),
                   gravitySeconds: seconds, hasReadings: hasHeartRate || !seconds.isEmpty)
    }
}
