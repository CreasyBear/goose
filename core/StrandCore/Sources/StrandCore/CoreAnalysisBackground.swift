import Foundation

extension CoreAnalysis {
    /// Whether the Android app is in the background, and the post-offload pass it put off there: Apple's
    /// `RescoreBackgroundScheduler` for the core's own pass queue, by the same shared rules
    /// (`RescoreBackgroundPolicy`). In the background a pass rests as long as it worked after each ten seconds of
    /// work, and a post-offload pass starts at most every 30 minutes. The one put off runs with the next offload
    /// past that spacing, which scores what both banked, or when the app comes to the front.
    public enum Background {
        private final class State: @unchecked Sendable {
            let lock = NSLock()
            /// True until the app reports a screen in front: a process the strap service started has none.
            var isBackground = true
            /// When the last pass that did any work started (Apple: the attempt time the spacing reads).
            var lastPassStartedAt: Date?
            var activePasses = 0
            var passInProgress: Bool { activePasses > 0 }
            /// The post-offload pass put off in the background, run when the app comes to the front.
            var owed: AnalysisRuns.Request?
            /// True while the strap hands over its history (`AnalysisRuns.holds`).
            var strapHolds: (@MainActor @Sendable () -> Bool)?
        }
        private static let state = State()

        public static var isBackground: Bool { state.lock.withLock { state.isBackground } }

        /// Hosts with their own scoring queue report visibility for the running pass only.
        /// The owner of an offload deferred by admit still collects it through set(background:).
        public static func setPacing(background: Bool) {
            state.lock.withLock { state.isBackground = background }
        }

        /// The app went to the background or came to the front (`analysis.background`). Returns the pass put off
        /// in the background when the app has just come to the front, for the caller to queue; nil otherwise.
        package static func set(background: Bool) -> AnalysisRuns.Request? {
            state.lock.withLock {
                state.isBackground = background
                guard !background, let owed = state.owed else { return nil }
                state.owed = nil
                return owed
            }
        }

        /// Whether a requested pass is queued now. Post-offload and steady-state backstop passes in the background
        /// follow `RescoreBackgroundPolicy`; deferred post-offload passes are kept as owed (backstop ticks never
        /// create or overwrite owed debt), and the reason goes to the strap log, as Apple logs its deferrals.
        ///
        /// Deadlock guard: any blocking caller completions (`ShadowSession.AnalysisReceipt`) are stripped from the
        /// stashed `owed` request (`owed.completions = []`) so the caller's receipt is settled immediately with
        /// `false` by `ShadowSession` and can never hang or double-complete when foreground resumes.
        package static func admit(_ request: AnalysisRuns.Request, now: Date = Date()) -> Bool {
            let isBackstop = request.settings.backstop && !request.settings.afterOffload
            guard request.settings.afterOffload || isBackstop else { return true }
            let deferredReason: String? = state.lock.withLock {
                let decision = RescoreBackgroundPolicy.decide(
                    isBackground: state.isBackground, isRealUpdate: !isBackstop,
                    rescoreAlreadyOwed: state.owed != nil, passInProgress: state.passInProgress,
                    secondsSinceLastAttempt: state.lastPassStartedAt.map { now.timeIntervalSince($0) })
                switch decision {
                case .run:
                    // This pass reads everything the put-off one would have: the debt is settled by it.
                    state.owed = nil
                    return nil
                case .deferToBackgroundTask(let reason):
                    if !isBackstop {
                        var stashed = request
                        stashed.completions = []
                        state.owed = stashed
                    }
                    return reason
                }
            }
            if let deferredReason {
                let tag = isBackstop ? "backstop" : "post-offload"
                PassLog.append("re-score: deferred (\(tag)) — \(deferredReason)")
                return false
            }
            return true
        }

        /// A pass got past its skip gate and is about to work (`AnalysisHost.passWillStart`).
        package static func passWillWork(now: Date = Date()) {
            state.lock.withLock { state.lastPassStartedAt = now }
        }

        /// Tracks overlapping in-flight passes in this process so one finishing does not prematurely clear
        /// `passInProgress` while another is still running.
        package static func passRunning(_ running: Bool) {
            state.lock.withLock {
                if running {
                    state.activePasses += 1
                } else {
                    state.activePasses = max(0, state.activePasses - 1)
                }
            }
        }

        /// What the running pass rests for, in front as well as in the background (`pace`).
        package static func rests(while strapHolds: (@MainActor @Sendable () -> Bool)?) {
            state.lock.withLock { state.strapHolds = strapHolds }
        }

        /// Apple's `RescoreBackgroundScheduler.paceIfBackgrounded`: rests after each quantum of work while the app
        /// is in the background. `mark` is the uptime the current stretch of work began, in nanoseconds.
        /// While the strap hands over its history the pass rests here until that is over, and then goes on with the next
        /// day. A day it scored before keeps the state it was read from, so new records make the next pass score it again.
        package static func pace(since mark: inout UInt64) async {
            while let holds = state.lock.withLock({ state.strapHolds }), await holds(), !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 250_000_000)
                mark = DispatchTime.now().uptimeNanoseconds
            }
            let workSeconds = Double(DispatchTime.now().uptimeNanoseconds &- mark) / 1_000_000_000
            let background = isBackground
            let rest = RescoreBackgroundPolicy.restSeconds(afterWorkSeconds: workSeconds, isBackground: background)
            if rest > 0 { try? await Task.sleep(nanoseconds: UInt64(rest * 1_000_000_000)) }
            if !background { await Task.yield() }
            if rest > 0 || !background { mark = DispatchTime.now().uptimeNanoseconds }
        }

        package static func resetForTesting(background: Bool) {
            state.lock.withLock {
                state.isBackground = background
                state.lastPassStartedAt = nil
                state.activePasses = 0
                state.owed = nil
                state.strapHolds = nil
            }
        }
    }
}
