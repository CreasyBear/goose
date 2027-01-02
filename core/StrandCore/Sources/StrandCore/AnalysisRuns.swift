import Foundation

/// The session's daily passes, one at a time, beside the frame queue rather than inside it. A pass takes longer than
/// the Kotlin client waits for a history chunk to be banked (`CORE_ACK_WAIT_MS`), so a pass in the frame queue held
/// the chunks behind it, the client held their acks and the strap stopped sending: the 2026-11-05 field log shows
/// this in every one of a day's 237 offloads, with the strap's backlog growing throughout.
///
/// Requests that wait become one: the pass that finally runs reads everything stored by then, so it answers them all.
///
/// Out of the queue is not off the actor, though, and that was not enough: a pass holds the main actor for far
/// longer than ten seconds, so the frames behind it were still not banked in time and the 2026-11-18 field log
/// showed the same loop again (#53, finding 1). So no pass starts while the strap is handing history over (`hold`, fed
/// by `OffloadWatch`), and one that runs already rests at its next step (`CoreAnalysis.Background.pace`).
///
/// That can take hours, and nobody waits for a score that long: who asks meanwhile, or was waiting when it began, is
/// answered `false` at once. On Android the caller holds the one lock for writers until then, and the strap's next block
/// needs it. The request stays, and runs when the strap is done.
@MainActor
package final class AnalysisRuns {
    package struct Request: Sendable {
        package var profile: CoreAnalysis.Profile
        package var settings: CoreAnalysis.Settings
        package var deviceId: String
        package var days: Int
        package var completions: [@Sendable (Bool) -> Void] = []
        package init(profile: CoreAnalysis.Profile, settings: CoreAnalysis.Settings, deviceId: String,
                     days: Int = 21, completions: [@Sendable (Bool) -> Void] = []) {
            self.profile = profile; self.settings = settings; self.deviceId = deviceId
            self.days = days; self.completions = completions
        }
    }

    private let pass: @MainActor (Request) async -> Void
    /// True while the strap is handing history over and the pass should wait.
    private let hold: @MainActor () -> Bool
    /// How many `pollStep` a pass that was put off waits for the app to ask: ten seconds.
    private static let momentsForTheApp = 40
    /// How often the hold is re-read. Small enough that the pass starts promptly once the burst ends.
    private let pollStep: Duration
    private var waiting: [Waiting] = []
    /// The pass that runs, and who waits for it.
    private var running: (ticket: Int, callers: Callers)?
    private var worker: Task<Void, Never>?
    private var requested = 0
    private var finished = 0
    private var settledCallbacks: [(ticket: Int, closing: Bool, completed: @Sendable () -> Void)] = []

    private struct Waiting {
        var request: Request, ticket: Int
        /// The strap was handing over its history, so nobody waits for this one any more.
        var isPutOff = false
    }

    /// Who waits for one pass. Each is answered once: by the pass, or before it by `strapBegan`.
    private final class Callers: @unchecked Sendable {
        private let lock = NSLock()
        private var waiting: [@Sendable (Bool) -> Void]
        init(_ waiting: [@Sendable (Bool) -> Void]) { self.waiting = waiting }
        func answer(_ committed: Bool) {
            let told = lock.withLock { () -> [@Sendable (Bool) -> Void] in
                defer { waiting = [] }
                return waiting
            }
            told.forEach { $0(committed) }
        }
    }

    package init(hold: @escaping @MainActor () -> Bool = { false },
                 pollStep: Duration = .milliseconds(250),
                 pass: @escaping @MainActor (Request) async -> Void) {
        self.hold = hold
        self.pollStep = pollStep
        self.pass = pass
    }

    /// Queues a pass. A request for another strap keeps its own pass, and a whole-history request stays one when a
    /// later ordinary request joins it, since only the first asks for the days the second would leave alone. For the
    /// same reason a pass that derives every day stays one when a post-offload pass joins it, either way round.
    package func request(_ request: Request) {
        requested += 1
        if let last = waiting.last, last.request.deviceId == request.deviceId,
           last.request.completions.isEmpty || request.completions.isEmpty ||
            (last.request.profile == request.profile && last.request.settings == request.settings) {
            var joined = (request.completions.isEmpty && !last.request.completions.isEmpty) ? last.request : request
            joined.days = max(request.days, last.request.days)
            joined.completions = last.request.completions + request.completions
            let a = last.request.settings
            let b = request.settings
            joined.settings.historyRescore = a.historyRescore || b.historyRescore
            let permitsReuse = a.permitsReuse && b.permitsReuse
            joined.settings.forceHistoryScan = joined.settings.historyRescore && !permitsReuse
            if joined.settings.historyRescore {
                joined.settings.afterOffload = false
                joined.settings.backstop = false
                joined.settings.rawMutation = false
            } else if !permitsReuse {
                joined.settings.afterOffload = false
                joined.settings.backstop = false
                joined.settings.rawMutation = false
            } else {
                let aSkip = a.afterOffload || a.backstop
                let bSkip = b.afterOffload || b.backstop
                if aSkip && bSkip {
                    joined.settings.afterOffload = a.afterOffload || b.afterOffload
                    joined.settings.backstop = !joined.settings.afterOffload
                    joined.settings.rawMutation = false
                } else {
                    joined.settings.afterOffload = false
                    joined.settings.backstop = false
                    joined.settings.rawMutation = true
                }
            }
            waiting[waiting.count - 1].request = joined
            waiting[waiting.count - 1].ticket = requested
        } else {
            waiting.append(Waiting(request: request, ticket: requested))
        }
        if holds { putOff(waiting.count - 1) }
        guard worker == nil else { return }
        worker = Task { @MainActor in await work() }
    }

    /// True while no pass may start and one that runs should rest. A store that is about to be replaced takes nothing
    /// from the strap any more and waits for every pass to end, so then they run.
    package var holds: Bool { !isClosing && hold() }
    private var isClosing: Bool { settledCallbacks.contains { $0.closing } }

    /// The strap begins to hand over its history. Whoever waits for a score is let go. The passes stay.
    package func strapBegan() {
        if let running {
            CoreAnalysis.PassLog.append("re-score: rests while the strap hands over its history")
            running.callers.answer(false)
        }
        for index in waiting.indices { putOff(index) }
        let letGo = settledCallbacks.filter { !$0.closing }
        settledCallbacks.removeAll { !$0.closing }
        letGo.forEach { $0.completed() }
    }

    private func putOff(_ index: Int) {
        if !waiting[index].isPutOff {
            CoreAnalysis.PassLog.append("re-score: waits until the strap has handed over its history")
        }
        waiting[index].isPutOff = true
        let callers = waiting[index].request.completions
        waiting[index].request.completions = []
        callers.forEach { $0(false) }
    }

    /// Calls `completed` once every pass requested so far has stored its results; later requests do not extend it.
    /// `closing` is for a store that is about to be replaced: nothing may write to it afterwards, so it waits for the
    /// passes that were put off as well. Anybody else does not wait for the strap.
    package func whenSettled(closing: Bool = true, _ completed: @escaping @Sendable () -> Void) {
        let ticket = closing ? requested : holds ? finished
            : waiting.last { !$0.isPutOff }?.ticket ?? running?.ticket ?? finished
        if finished >= ticket { completed() } else { settledCallbacks.append((ticket, closing, completed)) }
    }

    package func settled() async {
        await withCheckedContinuation { continuation in whenSettled { continuation.resume() } }
    }

    private func work() async {
        while !waiting.isEmpty {
            // Yield to the strap first. Sleeping hands the actor back, which is the whole point: the frame
            // loop runs, the chunks are banked and the client's acks go out on time.
            //
            // The app asks again when the strap is done. Its request joins the one that was put off, and so it hears
            // what that pass stored and shows it. An app that does not ask gets the pass a moment later all the same.
            var moments = 0
            while holds || (moments < Self.momentsForTheApp && !isClosing
                            && waiting[0].isPutOff && waiting[0].request.completions.isEmpty) {
                moments = holds ? 0 : moments + 1
                try? await Task.sleep(for: pollStep)
            }
            var next = waiting.removeFirst()
            let callers = Callers(next.request.completions)
            next.request.completions = [{ callers.answer($0) }]
            running = (next.ticket, callers)
            await pass(next.request)
            running = nil
            finished = next.ticket
            let done = settledCallbacks.filter { $0.ticket <= finished }
            settledCallbacks.removeAll { $0.ticket <= finished }
            done.forEach { $0.completed() }
        }
        worker = nil
    }
}
