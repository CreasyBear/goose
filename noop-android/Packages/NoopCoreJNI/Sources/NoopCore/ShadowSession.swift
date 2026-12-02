import Foundation
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore

/// The core running beside the Android app's own Kotlin pipeline (Android plan D-5, shadow step): the Kotlin
/// Bluetooth client hands every strap frame it receives to this session as well, and the core's Collector and
/// Backfiller decode and store them in the core's own store. Nothing here talks to the strap: the Backfiller's
/// trim acknowledgement is a no-op, because the Kotlin client still owns the link and acks history itself.
///
/// Calls arrive from Android's Bluetooth and IO threads. Each becomes an event on one stream, and a single task
/// on the main actor (where the Collector and Backfiller live) works through it in arrival order, so a history
/// chunk's START, records and END reach the Backfiller exactly as the strap sent them. The daily pass is the one
/// exception: it starts in order with the frames, then runs beside them (`AnalysisRuns`) and waits while the
/// strap is still handing history over (`OffloadWatch`).
public enum ShadowSession {
    public enum Event: Sendable {
        case family(whoop5: Bool)
        case clock(device: Int, wall: Int)
        case live([UInt8], receivedAt: Int)
        case offloadBegin(continuedAfterRows: Bool)
        case offload([UInt8])
        case attemptBegin(Int64, Bool)
        case attemptFrame(Int64, [UInt8], proof: EndProof?)
        case offloadEnded(Int64)
        case flush
        /// Starts a new tally, in order with the frames: the Kotlin client resets its own counters per link.
        case resetTally
        /// Runs the daily analysis on the core's store with the wearer's profile; `today` holds the result.
        case analyze(CoreAnalysis.Profile, CoreAnalysis.Settings, days: Int = 21, completion: (@Sendable (Bool) -> Void)? = nil)
        /// Marks completion of the events queued before this callback.
        case barrier(@Sendable () -> Void)
        /// The strap the frames that follow belong to, after an in-process strap switch (`setDevices`).
        case device(String)
    }

    /// Created only for a CRC-verified END. The stream event retains the original receipt object
    /// so eviction or re-offer cannot redirect a suspended ingest's completion to a later waiter.
    public struct EndProof: Sendable {
        fileprivate let result: OffloadResult
        fileprivate let digest: String

        fileprivate static func digest(_ frame: [UInt8]) -> String {
            ChargeModelHash.sha256Hex(Data(frame).base64EncodedString())
        }
    }

    /// What the core banked from history since the session started, per stream.
    public struct Tally: Sendable, Equatable {
        public var hr = 0, rr = 0, gravity = 0, spo2 = 0, skinTemp = 0, resp = 0, events = 0, battery = 0
        public var line: String {
            "hr=\(hr) rr=\(rr) gravity=\(gravity) spo2=\(spo2) skinTemp=\(skinTemp) resp=\(resp) events=\(events) battery=\(battery)"
        }
    }

    private final class State: @unchecked Sendable {
        let lock = NSLock()
        let scoped = OffloadReceipts()
        var family = DeviceFamily.whoop4
        var attemptFamily = DeviceFamily.whoop4
        var writerGeneration: UInt64 = 0
        var bankedChunks: [[UInt8]] = []
        var bankedWaiters: [[UInt8]: [OffloadResult]] = [:]
        var continuation: AsyncStream<Event>.Continuation?
        var tally = Tally()
        var processed = 0
        var witness: CoreAnalysis.Witness?
        var today: String?
        var store: WhoopStore?
        var path = ""
        var deviceId = ""
        /// Every registered WHOOP, archived ones included, in registry order: the union reads cover them all
        /// as Apple's `Repository.registeredWhoopIds` and Android's Room `rawWhoopSourceIds` do.
        var registeredWhoopIds: [String] = []
        /// Replaces the daily pass in a test that has to hold one open.
        var analysisPassForTesting: (@MainActor @Sendable () async -> Void)?
    }
    private static let state = State()

    /// Opens the core's store at `path` and starts the session for `deviceId`; a second call while one runs does
    /// nothing. Returns 0, or a negative value when the store cannot be opened. Blocks while the store opens.
    public static func start(path: String, deviceId: String) -> Int32 {
        state.lock.lock()
        let openingGeneration = state.writerGeneration
        let running = state.continuation != nil
        state.lock.unlock()
        if running { return 0 }
        final class Box: @unchecked Sendable { var store: WhoopStore? }
        let box = Box()
        let opened = DispatchSemaphore(value: 0)
        Task.detached {
            box.store = try? await WhoopStore(path: path)
            opened.signal()
        }
        opened.wait()
        guard let store = box.store else { return -1 }
        let (stream, continuation) = AsyncStream<Event>.makeStream(bufferingPolicy: .unbounded)
        state.lock.lock()
        guard openingGeneration == state.writerGeneration else { state.lock.unlock(); return -1 }
        guard state.continuation == nil else { state.lock.unlock(); return 0 }
        state.family = .whoop4
        state.continuation = continuation
        state.witness = nil
        state.store = store
        state.path = path
        state.deviceId = deviceId
        state.tally = Tally()
        state.processed = 0
        let generation = state.writerGeneration
        state.lock.unlock()
        Task { @MainActor in
            await run(stream: stream, store: store, deviceId: deviceId, generation: generation)
        }
        return 0
    }

    /// Replaces the daily pass of the sessions started from now on; nil restores it.
    static func setAnalysisPassForTesting(_ pass: (@MainActor @Sendable () async -> Void)?) {
        state.lock.withLock { state.analysisPassForTesting = pass }
    }

    /// Queues one event. False means no consumer accepted it.
    @discardableResult
    public static func send(_ event: Event) -> Bool {
        state.lock.withLock {
            guard let stream = state.continuation else { return false }
            switch event {
            case .family(let five): state.family = five ? .whoop5 : .whoop4
            case .offloadBegin: state.scoped.retire()
            default: break
            }
            guard case .enqueued = stream.yield(event) else { return false }
            return true
        }
    }

    public static func beginAttempt(_ attempt: Int64, continued: Bool) -> Bool {
        state.lock.withLock {
            guard attempt > 0, let stream = state.continuation,
                  case .enqueued = stream.yield(.attemptBegin(attempt, continued)) else { return false }
            state.scoped.retire()
            state.scoped.attempt = attempt
            state.attemptFamily = state.family
            return true
        }
    }

    public static func offer(_ attempt: Int64, frame: [UInt8], receipt: Int64? = nil) -> Bool {
        state.lock.withLock {
            guard state.scoped.attempt == attempt, let stream = state.continuation else { return false }
            let parsed = parseFrame(frame, family: state.attemptFamily)
            guard parsed.ok else { return false }
            let proof: EndProof?
            if parsed.typeName == "METADATA", case .string(let name) = parsed.parsed["meta_type"],
               name.hasPrefix("HISTORY_END") {
                // Exclude the CRC trailer from the eight-byte end_data field.
                guard let receipt, case .end = classifyHistoricalMeta(parsed),
                      frame.count >= (state.attemptFamily == .whoop5 ? 33 : 29),
                      let result = state.scoped.register(receipt) else { return false }
                proof = EndProof(result: result, digest: EndProof.digest(frame))
            } else {
                guard receipt == nil else { return false }
                proof = nil
            }
            guard case .enqueued = stream.yield(.attemptFrame(attempt, frame, proof: proof)) else {
                proof?.result.finish(false)
                return false
            }
            return true
        }
    }

    public static func endAttempt(_ attempt: Int64) {
        state.lock.withLock {
            guard state.scoped.attempt == attempt else { return }
            state.scoped.retire()
            failLegacyWaiters()
            state.continuation?.yield(.offloadEnded(attempt))
        }
    }

    public static func awaitReceipt(_ attempt: Int64, receipt: Int64, timeout: TimeInterval) -> Bool {
        let deadline = deadline(after: timeout)
        let entry: OffloadResult? = state.lock.withLock {
            guard state.scoped.attempt == attempt, let entry = state.scoped[receipt] else { return nil }
            if timeout > 0, entry.result == nil { entry.deadline = min(entry.deadline ?? .distantFuture, deadline) }
            return entry
        }
        guard let entry else { return false }
        let waited = entry.ready.wait(timeout: deadline)
        return state.lock.withLock {
            guard state.scoped.attempt == attempt, state.scoped[receipt] === entry else { return false }
            if waited == .timedOut {
                if timeout > 0 { entry.finish(false) }
                return false
            }
            return entry.result == true
        }
    }

    /// One result for one admitted request. Waiting never consults the session's diagnostic state.
    public final class AnalysisReceipt: @unchecked Sendable {
        private let ready = DispatchGroup()
        private var committed = false

        fileprivate init() { ready.enter() }
        fileprivate func finish(_ result: Bool) { committed = result; ready.leave() }

        public func wait() -> Bool {
            guard !Thread.isMainThread else { return false }
            ready.wait()
            return committed
        }
    }

    /// Each stream belongs to one store. Admission under the device-switch lock binds the pass to its owner.
    public static func queueAnalysis(owner: String, profile: CoreAnalysis.Profile, settings: CoreAnalysis.Settings,
                                     days: Int = 21) -> AnalysisReceipt? {
        state.lock.withLock {
            guard state.deviceId == owner, let stream = state.continuation else { return nil }
            let receipt = AnalysisReceipt()
            guard case .enqueued = stream.yield(.analyze(profile, settings, days: days) { receipt.finish($0) }) else { return nil }
            return receipt
        }
    }

    /// Async single-flight analysis admission through `AnalysisRuns` (used by `analysis.rescoreAfterEdit`
    /// so user edits serialize cleanly with offload and maintenance passes without blocking any thread).
    public static func enqueueAnalysisAsync(owner: String, profile: CoreAnalysis.Profile,
                                            settings: CoreAnalysis.Settings, days: Int = 21) async -> Bool {
        await withCheckedContinuation { continuation in
            let queued: Bool = state.lock.withLock {
                guard state.deviceId == owner, let stream = state.continuation else { return false }
                guard case .enqueued = stream.yield(.analyze(profile, settings, days: days) { committed in
                    continuation.resume(returning: committed)
                }) else { return false }
                return true
            }
            if !queued {
                continuation.resume(returning: false)
            }
        }
    }

    /// Waits for events already queued, including analysis and its stored results. Call only from a
    /// background thread: the worker needs the main actor. False when no worker accepts the barrier.
    public static func awaitQueuedEvents() -> Bool {
        guard !Thread.isMainThread else { return false }
        let completed = DispatchSemaphore(value: 0)
        state.lock.lock()
        guard let continuation = state.continuation else { state.lock.unlock(); return false }
        let queued = continuation.yield(.barrier { completed.signal() })
        state.lock.unlock()
        guard case .enqueued = queued else { return false }
        completed.wait()
        return true
    }

    /// The history the core banked so far, and how many events it has worked through.
    public static var tally: Tally {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.tally
    }

    /// A reader over the session's store for the screens (`CoreRead`); nil before a session started.
    public static var reader: StoreReader? {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.store.map {
            StoreReader(store: $0, activeDeviceId: state.deviceId, registeredWhoopIds: state.registeredWhoopIds)
        }
    }

    /// The active strap and every registered WHOOP, from Android's device registry. A changed active id also
    /// re-points the session's writers, in order with the frames already queued, so a strap switch inside one
    /// process files the new strap's frames, its scores and the screens' reads under the new id. Before a session
    /// starts only the registered ids are kept: `start` names the active strap. Nil registered ids keep the list.
    public static func setDevices(activeDeviceId: String, registeredWhoopIds: [String]?) {
        let active = activeDeviceId.trimmingCharacters(in: .whitespaces)
        let registered = registeredWhoopIds?.reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } }
        state.lock.lock()
        if let registered { state.registeredWhoopIds = registered }
        var continuation: AsyncStream<Event>.Continuation?
        if let running = state.continuation, !active.isEmpty, active != state.deviceId {
            state.witness = nil
            retireWriter()
            state.deviceId = active
            continuation = running
        }
        // Yielded under the lock, so two switches reach the worker in the order they changed the id.
        continuation?.yield(.device(active))
        state.lock.unlock()
    }

    /// The active strap id the session files frames and reads under; empty before a session started.
    public static var activeDeviceId: String {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.deviceId
    }

    /// All registered WHOOP ids currently tracked by the session.
    public static var registeredWhoopIds: [String] {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.registeredWhoopIds
    }

    /// The open store and the file it lives in, for the backup export and import; nil before a session started.
    public static var storeAndPath: (store: WhoopStore, path: String)? {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.store.map { ($0, state.path) }
    }

    static func recordWitness(_ witness: CoreAnalysis.Witness, store: WhoopStore, deviceId: String) {
        state.lock.withLock {
            if state.store === store && state.deviceId == deviceId { state.witness = witness }
        }
    }

    static var analysisWitness: CoreAnalysis.Witness? { state.lock.withLock { state.witness } }

    /// Today’s aggregate scores from the last analysis.
    public static var today: String? {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.today
    }

    public static var processedEvents: Int {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.processed
    }

    /// How many banked chunks are remembered; more than an offload acks between two Kotlin acks.
    static let bankedMemory = 256

    private static func retireWriter() {
        state.writerGeneration &+= 1
        state.scoped.retire()
        state.bankedChunks.removeAll()
        failLegacyWaiters()
    }

    private static func failLegacyWaiters() {
        for waiters in state.bankedWaiters.values { waiters.forEach { $0.finish(false) } }
        state.bankedWaiters.removeAll()
    }

    private static func deadline(after seconds: TimeInterval) -> DispatchTime {
        guard seconds < Double(Int64.max) / 1e9 else { return .distantFuture }
        return .now() + max(0, seconds)
    }

    public static func awaitBanked(endData: [UInt8], timeout: TimeInterval) -> Bool {
        let deadline = deadline(after: timeout)
        state.lock.lock()
        if state.bankedChunks.contains(endData) { state.lock.unlock(); return true }
        guard timeout > 0, state.continuation != nil else { state.lock.unlock(); return false }
        let waiter = OffloadResult()
        waiter.deadline = deadline
        state.bankedWaiters[endData, default: []].append(waiter)
        state.lock.unlock()
        let waited = waiter.ready.wait(timeout: deadline)
        return state.lock.withLock {
            state.bankedWaiters[endData]?.removeAll { $0 === waiter }
            if state.bankedWaiters[endData]?.isEmpty == true { state.bankedWaiters[endData] = nil }
            return waited == .success && waiter.result == true
        }
    }

    /// Ends the session after the events already queued.
    public static func stop() {
        state.lock.lock()
        let continuation = state.continuation
        retireWriter()
        state.continuation = nil
        state.lock.unlock()
        continuation?.finish()
    }

    @MainActor
    private static func run(stream: AsyncStream<Event>, store: WhoopStore, deviceId: String, generation: UInt64) async {
        var generation = generation
        let collector = Collector(store: store, deviceId: deviceId)
        var deviceId = deviceId
        var attempt: Int64?
        var attemptFamily = DeviceFamily.whoop4
        var armed: (result: OffloadResult, token: [UInt8])?
        let backfiller = Backfiller(
            store: store, deviceId: deviceId,
            // The Kotlin client owns the link and sends the ack. The Backfiller calls this only after the chunk is
            // persisted and its cursor set, so it marks the chunk banked; `awaitBanked` lets Kotlin hold its ack
            // until then (Android plan E-4, the safe-trim rule).
            ackTrim: { _, token in
                state.lock.withLock {
                    guard state.writerGeneration == generation else { return }
                    if let attempt {
                        guard state.scoped.attempt == attempt else { return }
                        if let armed, armed.token == token { armed.result.finish(true) }
                    }
                    state.bankedChunks.append(token)
                    if state.bankedChunks.count > bankedMemory { state.bankedChunks.removeFirst() }
                    state.bankedWaiters.removeValue(forKey: token)?.forEach { $0.finish(true) }
                }
            },
            onBankedOffload: { counts in
                state.lock.withLock {
                    guard state.writerGeneration == generation else { return }
                    state.tally.hr += counts.hr; state.tally.rr += counts.rr
                    state.tally.gravity += counts.gravity; state.tally.spo2 += counts.spo2
                    state.tally.skinTemp += counts.skinTemp; state.tally.resp += counts.resp
                    state.tally.events += counts.events; state.tally.battery += counts.battery
                }
            })
        let passForTesting = state.lock.withLock { state.analysisPassForTesting }
        // While the strap is handing history over, the daily pass waits: it would otherwise hold this actor
        // for longer than the client waits for a chunk to be banked (#53, finding 1).
        let offload = OffloadWatch()
        let analyses = AnalysisRuns(hold: { offload.holdsAnalysis() }) { request in
            if let passForTesting {
                await passForTesting()
                request.completions.forEach { $0(false) }
                return
            }
            let registered = ShadowSession.registeredWhoopIds
            let result = await CoreAnalysis.runWithOutcome(store: store, deviceId: request.deviceId, profile: request.profile,
                                                          settings: request.settings, days: request.days, registeredWhoopIds: registered)
            state.lock.withLock {
                if state.store === store && state.deviceId == request.deviceId {
                    state.today = result.today?.line ?? "no computed row for today"
                }
            }
            request.completions.forEach { $0(result.committed) }
        }
        var family = DeviceFamily.whoop4
        func retire() {
            backfiller.linkEnded()
            backfiller.timeoutFired()
            offload.ended()
            attempt = nil
            armed = nil
        }
        for await event in stream {
            switch event {
            case .family(let whoop5):
                family = whoop5 ? .whoop5 : .whoop4
                collector.family = family
                // Live frames carry real-unix seconds on a 5/MG; on a 4.0 the Kotlin client dates live records
                // by its own anchor, so the core uses the same identity reference until a clock arrives.
                if collector.clockRef == nil {
                    let now = Int(Date().timeIntervalSince1970)
                    collector.clockRef = ClockRef(device: now, wall: now)
                }
            case .clock(let device, let wall):
                backfiller.clockRef = ClockRef(device: device, wall: wall)
            case .live(let frame, let receivedAt):
                collector.ingest(frame, receivedAt: receivedAt)
            case .offloadEnded(let id):
                if attempt == id { retire() }
            case .attemptBegin(let id, let continued):
                retire()
                guard state.lock.withLock({ state.scoped.attempt == id }) else { continue }
                attempt = id
                attemptFamily = family
                offload.began()
                backfiller.begin(family: family, continuedAfterRows: continued)
            case .attemptFrame(let id, let frame, let proof):
                guard attempt == id, state.lock.withLock({ state.scoped.attempt == id }) else { continue }
                if let proof {
                    guard proof.digest == EndProof.digest(frame),
                          let token = Backfiller.endData(from: frame, family: attemptFamily) else {
                        state.lock.withLock { proof.result.finish(false) }
                        continue
                    }
                    armed = (proof.result, token)
                }
                offload.frameArrived()
                await backfiller.ingest(frame)
                if let proof { state.lock.withLock { proof.result.finish(false) } }
                armed = nil
            case .offloadBegin(let continued):
                retire()
                offload.began()
                backfiller.begin(family: family, continuedAfterRows: continued)
            case .offload(let frame):
                guard attempt == nil else { continue }
                offload.frameArrived()
                await backfiller.ingest(frame)
            case .flush:
                await collector.flush()
            case .resetTally:
                state.lock.withLock { if state.store === store { state.tally = Tally() } }
            case .analyze(let profile, let settings, let days, let completion):
                await collector.flush()
                var request = AnalysisRuns.Request(profile: profile, settings: settings, deviceId: deviceId, days: days)
                if let completion { request.completions.append(completion) }
                // A post-offload pass in the background may be put off, as Apple spaces them (`Background`).
                // CRITICAL DEADLOCK GUARD: when deferred, settle any blocking `AnalysisReceipt` immediately with
                // `false` (`Background.admit` strips `owed.completions` before stashing `owed`) so `analyzeAndWait`
                // never hangs.
                if CoreAnalysis.Background.admit(request) {
                    analyses.request(request)
                } else {
                    request.completions.forEach { $0(false) }
                }
            case .barrier(let completed):
                analyses.whenSettled(completed)
            case .device(let id):
                retire()
                // The live rows buffered so far belong to the previous strap.
                await collector.flush()
                CoreAnalysis.invalidateRetainedEngine()
                deviceId = id
                generation &+= 1
                collector.deviceId = id
                backfiller.deviceId = id
            }
            state.lock.withLock { if state.store === store { state.processed += 1 } }
        }
        retire()
        await collector.flush()
        await analyses.settled()
        CoreAnalysis.invalidateRetainedEngine()
    }
}
