#if DEBUG
import Foundation
import os

/// Debug-only UI-test hook: with `argument` at launch, the shell's Health status reads wait until the test runner posts
/// the `release` Darwin notification, then read HealthKit as usual. It lets a UI test use the first screen while the
/// status is still unknown, then watch the real answer land, without sleeping or touching Health data. Release builds
/// never compile it.
final class GooseUITestHealthGate: Sendable {
    static let argument = "-GOOSE_UITEST_HOLD_HEALTH_STATUS"
    static let release = "io.github.creasybear.goose.uitest.health-status.release"

    private struct State: Sendable {
        var isOpen = false
        var waiters: [CheckedContinuation<Void, Never>] = []
    }

    // Guarded by `state` lock; the observer stays for the app's lifetime (one gate per launch).
    private let state = OSAllocatedUnfairLock(initialState: State())

    init() {
        let observer = Unmanaged.passRetained(self).toOpaque()
        CFNotificationCenterAddObserver(CFNotificationCenterGetDarwinNotifyCenter(), observer, { _, observer, _, _, _ in
            guard let observer else { return }
            Unmanaged<GooseUITestHealthGate>.fromOpaque(observer).takeUnretainedValue().open()
        }, Self.release as CFString, nil, .deliverImmediately)
    }

    /// Returns once the runner has released the gate (immediately after that).
    func opened() async {
        await withCheckedContinuation { continuation in
            let alreadyOpen = state.withLock { state -> Bool in
                if state.isOpen { return true }
                state.waiters.append(continuation)
                return false
            }
            if alreadyOpen { continuation.resume() }
        }
    }

    private func open() {
        let ready = state.withLock { state -> [CheckedContinuation<Void, Never>] in
            state.isOpen = true
            let waiters = state.waiters
            state.waiters = []
            return waiters
        }
        ready.forEach { $0.resume() }
    }
}
#endif
