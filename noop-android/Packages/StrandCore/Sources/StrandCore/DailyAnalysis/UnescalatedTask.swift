import Foundation

// MARK: - Running work at a priority the caller cannot raise
//
// `Task.detached(priority: .utility) { … }` does NOT keep that priority when a higher-priority task
// `await`s its `.value`. Awaiting a task records a DEPENDENCY, and the Swift runtime escalates the
// awaited task to the waiter's priority so it cannot be starved by the thing waiting on it. Everything
// that reaches the analysis scan is main-actor isolated, so the whole chain — `runAnalysisMaintenance`
// → `analyzeRecent` → `runAnalysisQueue` → `performAnalyzeRecent` → the detached scan — runs at the
// UI's own quality of service. The `.utility` in the source is a comment, not a behaviour.
//
// That is the mechanism behind "the app stutters for seconds while a 21-day pass runs": the scan is not
// blocking the main actor, it is competing with it for CPU and memory bandwidth as an equal.
//
// The way out is to await something that is NOT a task. A continuation carries no dependency edge, so
// the runtime has nothing to escalate through and the detached task keeps the priority it was given.
// Cancellation has to be re-attached by hand for the same reason — that is what the handler below is
// for, and it is the part that would silently rot if it were left out.

/// Holds the in-flight task so a cancellation arriving before, during or after its creation still lands.
private final class UnescalatedTaskBox: @unchecked Sendable {
    private let lock = NSLock()
    private var task: Task<Void, Never>?
    private var cancelled = false

    /// Cancellation can arrive BEFORE the task exists — the handler is installed first. Adopting a task
    /// into an already-cancelled box therefore cancels it immediately rather than losing the signal.
    package func adopt(_ incoming: Task<Void, Never>) {
        lock.lock()
        let alreadyCancelled = cancelled
        if !alreadyCancelled { task = incoming }
        lock.unlock()
        if alreadyCancelled { incoming.cancel() }
    }

    package func cancel() {
        lock.lock()
        cancelled = true
        let inFlight = task
        lock.unlock()
        inFlight?.cancel()
    }
}

/// Run `work` off the current actor at a priority the awaiting caller cannot escalate.
///
/// Use instead of `await Task.detached(priority:)` wherever the caller is (or may be) main-actor bound
/// and the work is long enough to be felt. The result crosses back through the continuation rather than
/// through `Task.Success`, which is also what lets non-`Sendable` results — `DayScan` is deliberately
/// one — cross exactly as they did before.
package func runUnescalated<T>(priority: TaskPriority = .utility,
                       _ work: @escaping @Sendable () async -> T) async -> T {
    let box = UnescalatedTaskBox()
    return await withTaskCancellationHandler {
        await withCheckedContinuation { (continuation: CheckedContinuation<T, Never>) in
            box.adopt(Task.detached(priority: priority) {
                continuation.resume(returning: await work())
            })
        }
    } onCancel: {
        box.cancel()
    }
}
