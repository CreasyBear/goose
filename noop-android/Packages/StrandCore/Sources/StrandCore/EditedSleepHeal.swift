import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// Explicit restaging of user-selected windows; background analysis reads locked edits without rewriting them.
public enum EditedSleepHeal {
    /// Which stager and refinement re-stage a window; both are Lab switches the wearer can flip.
    public struct Staging: Sendable, Equatable {
        public var method: SleepStager.Method
        public var motionAwareWake: Bool
        public var sleepV2: Bool { method.usesV2Stages }
        public init(method: SleepStager.Method, motionAwareWake: Bool) {
            self.method = method; self.motionAwareWake = motionAwareWake
        }
        public init(sleepV2: Bool, motionAwareWake: Bool) {
            self.init(method: sleepV2 ? .v2 : .v1, motionAwareWake: motionAwareWake)
        }
        /// The value stored after a heal; a change re-stages every edited night once.
        public var signature: String { "sleepMethod=\(method.rawValue)|motionAwareWake=\(motionAwareWake ? 1 : 0)" }
    }

    /// Return nil when the locked half-open window has fewer than 20 distinct usable gravity seconds
    /// or less than half its elapsed time on a cell with admitted gravity or HR.
    public static func restage(store: WhoopStore, deviceId: String, start: Int, end: Int,
                               staging: Staging) async -> String? {
        guard end > start else { return nil }
        let lo = start - 3_600, hi = end + 3_600
        let grav = (try? await store.gravitySamples(deviceId: deviceId, from: lo, to: hi, limit: Int.max)) ?? []
        let goodGravity = Set(grav.lazy.filter {
            $0.ts >= start && $0.ts < end && $0.x.isFinite && $0.y.isFinite && $0.z.isFinite
                && ($0.x != 0 || $0.y != 0 || $0.z != 0)
        }.map(\.ts))
        guard goodGravity.count >= 20 else { return nil }
        let hr = (try? await store.hrSamples(deviceId: deviceId, from: lo, to: hi, limit: Int.max)) ?? []
        var cells = Set(goodGravity.map { ($0 - start) / 30 })
        for h in hr where h.ts >= start && h.ts < end && (25...240).contains(h.bpm) {
            cells.insert((h.ts - start) / 30)
        }
        let scorableSeconds = cells.reduce(0) { $0 + min(30, end - start - $1 * 30) }
        guard 2 * scorableSeconds >= end - start else { return nil }
        let rr = (try? await store.rrIntervals(deviceId: deviceId, from: lo, to: hi, limit: Int.max)) ?? []
        // Same provenance refusal as the nightly scan: an Oura ring's respiration rows are its own per-window
        // rate, not the ~1 Hz raw waveform this stager reads (`OuraRespScale.forScoring`).
        let resp = OuraRespScale.forScoring(
            (try? await store.respSamples(deviceId: deviceId, from: lo, to: hi, limit: Int.max)) ?? [],
            deviceId: deviceId)
        let steps = staging.motionAwareWake
            ? ((try? await store.stepSamples(deviceId: deviceId, from: lo, to: hi, limit: Int.max)) ?? [])
            : []
        let useV2 = staging.sleepV2, refine = staging.motionAwareWake
        let segs = await Task.detached(priority: .utility) {
            let staged = useV2
                ? SleepStagerV2.stageSession(start: start, end: end, grav: grav, hr: hr, rr: rr, resp: resp)
                : SleepStager.stageSession(start: start, end: end, grav: grav, hr: hr, rr: rr, resp: resp)
            return WakeMotionRefinement.apply(staged, grav: grav, steps: steps, enabled: refine)
        }.value
        return AnalyticsEngine.encodeStages(segs)
    }

    /// W5.3 S07 two-class (`"asleep"` / `"wake"`) binary staging for an accepted or manually added nap.
    /// Reads preceding 4h HR for the awake anchor; never fabricates Light/Deep/REM and never falls back
    /// to all-`"wake"` when raw is absent.
    public static func restageNap(store: WhoopStore, deviceId: String, start: Int, end: Int) async throws -> String? {
        guard end > start else { return nil }
        let lo = start - 14_400, hi = end + 300
        let grav = try await store.gravitySamples(deviceId: deviceId, from: start, to: end, limit: Int.max)
        let hr = try await store.hrSamples(deviceId: deviceId, from: lo, to: hi, limit: Int.max)
        let res = SleepNapStaging.twoClass(start: start, end: end, gravity: grav, hr: hr, allowNoRawFallback: true)
        guard !res.segments.isEmpty else { return nil }
        return AnalyticsEngine.encodeStages(res.segments)
    }

}
