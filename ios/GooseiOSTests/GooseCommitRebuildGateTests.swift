import Testing
@testable import GooseiOS

/// The background rebuild rule, on an injected clock: every commit rebuilds in the foreground; away from it a commit
/// marks the bundle stale, at most one rebuild runs per 15 minutes, and the return to the foreground rebuilds once.
struct GooseCommitRebuildGateTests {
    private let t0 = ContinuousClock.now
    private func at(minutes: Double) -> ContinuousClock.Instant { t0.advanced(by: .seconds(minutes * 60)) }

    @Test func everyForegroundCommitRebuilds() {
        var gate = GooseCommitRebuildGate()
        for minute in 0..<5 {
            #expect(gate.commit(at: at(minutes: Double(minute) / 2), liveActivityRunning: false) == .rebuild)
        }
        #expect(!gate.isStale)
    }

    @Test func aCommitInTheBackgroundMarksStaleAndForegroundRebuildsOnce() {
        var gate = GooseCommitRebuildGate()
        do { let changed = gate.sceneChanged(isActive: false, at: at(minutes: 0)); #expect(!changed) }
        // Live heart-rate commits every 30 s for ten minutes: none rebuilds.
        for step in 1...20 {
            #expect(gate.commit(at: at(minutes: Double(step) / 2), liveActivityRunning: false) == .markStale)
        }
        #expect(gate.isStale)
        do { let changed = gate.sceneChanged(isActive: true, at: at(minutes: 11)); #expect(changed) }
        #expect(!gate.isStale)
        // A second activation with nothing held back rebuilds nothing.
        do { let changed = gate.sceneChanged(isActive: true, at: at(minutes: 11.5)); #expect(!changed) }
    }

    @Test func theForegroundRebuildsNothingWhenNoCommitWasHeldBack() {
        var gate = GooseCommitRebuildGate()
        do { let changed = gate.sceneChanged(isActive: false, at: at(minutes: 0)); #expect(!changed) }
        do { let changed = gate.sceneChanged(isActive: true, at: at(minutes: 30)); #expect(!changed) }
    }

    @Test func theBackgroundAllowsAtMostOneRebuildPerFifteenMinutes() {
        var gate = GooseCommitRebuildGate()
        _ = gate.sceneChanged(isActive: false, at: at(minutes: 0))
        var rebuilds: [Double] = []
        // One commit every 30 s for 61 minutes.
        for step in 1...122 {
            let minute = Double(step) / 2
            if gate.commit(at: at(minutes: minute), liveActivityRunning: false) == .rebuild { rebuilds.append(minute) }
        }
        #expect(rebuilds == [15, 30, 45, 60])
        for (earlier, later) in zip(rebuilds, rebuilds.dropFirst()) { #expect(later - earlier >= 15) }
        // The 30 s of commits after the last rebuild are still stale.
        #expect(gate.isStale)
    }

    @Test func justUnderFifteenMinutesStillWaits() {
        var gate = GooseCommitRebuildGate()
        _ = gate.sceneChanged(isActive: false, at: at(minutes: 0))
        #expect(gate.commit(at: t0.advanced(by: .seconds(15 * 60) - .milliseconds(1)), liveActivityRunning: false) == .markStale)
        #expect(gate.commit(at: t0.advanced(by: .seconds(15 * 60)), liveActivityRunning: false) == .rebuild)
    }

    @Test func anInactiveSceneCountsAsAway() {
        var gate = GooseCommitRebuildGate()
        // `.inactive` (Control Center, the app switcher) reaches the gate as not active, then `.background` again.
        _ = gate.sceneChanged(isActive: false, at: at(minutes: 0))
        _ = gate.sceneChanged(isActive: false, at: at(minutes: 0.1))
        #expect(gate.commit(at: at(minutes: 1), liveActivityRunning: false) == .markStale)
        // The window started when the scene first left the foreground, not at the second report.
        #expect(gate.commit(at: at(minutes: 15), liveActivityRunning: false) == .rebuild)
    }

    @Test func aRunningLiveActivityKeepsTheForegroundRule() {
        var gate = GooseCommitRebuildGate()
        _ = gate.sceneChanged(isActive: false, at: at(minutes: 0))
        #expect(gate.commit(at: at(minutes: 1), liveActivityRunning: false) == .markStale)
        for step in 2...6 {
            #expect(gate.commit(at: at(minutes: Double(step) / 2 + 1), liveActivityRunning: true) == .rebuild)
        }
        // The activity's rebuilds left nothing stale, so the foreground has nothing to catch up on.
        do { let changed = gate.sceneChanged(isActive: true, at: at(minutes: 5)); #expect(!changed) }
    }

    @Test func aFreshGateIsActive() {
        let gate = GooseCommitRebuildGate()
        #expect(gate.isActive && !gate.isStale && gate.windowStart == nil)
    }
}
