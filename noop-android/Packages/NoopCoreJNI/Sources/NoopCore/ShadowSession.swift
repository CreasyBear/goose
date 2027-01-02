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
///
/// History comes by `open` and `syncBegin` to `syncEnd`. The core takes every frame, stores the rows, keeps what becomes no
/// row in the strap's own archive, and gives back the bytes that tell the strap or none. `offloadBegin` and `offload` hand
/// over history without any of that. The replay on a device uses them, and they go with it (step 8).
package enum ShadowSession {
    package enum Event: Sendable {
        case family(whoop5: Bool)
        case clock(device: Int, wall: Int)
        case live([UInt8], receivedAt: Int)
        /// The newest reading of the standard heart-rate service, which the phone hands over by `live.storeReadings`.
        case standard(StandardHRReading)
        case offloadBegin(continuedAfterRows: Bool)
        case offload([UInt8])
        case attemptBegin(Int64, Bool, family: DeviceFamily, offWrist: Bool)
        case attemptExternalRange(Int64, ExternalTrimRange?)
        case attemptNoteLoss(Int64, Int64, reply: @Sendable (Bool) -> Void)
        case attemptFrame(Int64, [UInt8], proof: EndProof?, origin: StrapFrameOrigin = .unknown)
        case attemptHostAckSubmitted(Int64, Int64, [UInt8], String, Bool, reply: @Sendable (Bool) -> Void)
        case attemptConfirmCandidateRawDurable(Int64, Int64, [UInt8], String, Int, Int64, String, HistoryCommitPermit, reply: @Sendable (HistoryBlockAnswer) -> Void)
        /// Ends one sync and gives its totals.
        case syncEnded(Int64, reply: @Sendable (HistorySyncAnswer) -> Void)
        /// User-confirmed manual clear of a persisted strap sync hold for `deviceId` (refused mid-sync).
        case clearPersistedHold(String, reply: @Sendable (Bool) -> Void)
        /// Reads the archives again that this version of the app has not read yet.
        case replay(appVersion: String)
        case flush
        /// Starts a new tally, in order with the frames: the Kotlin client resets its own counters per link.
        case resetTally
        /// Runs the daily analysis on the core's store with the wearer's profile; `today` holds the result.
        case analyze(CoreAnalysis.Profile, CoreAnalysis.Settings, days: Int = 21, completion: (@Sendable (Bool) -> Void)? = nil)
        /// Marks completion of the events queued before this callback (`AnalysisRuns.whenSettled`).
        case barrier(closing: Bool, @Sendable () -> Void)
        /// The strap the frames that follow belong to, after an in-process strap switch (`setDevices`).
        case device(String)
    }

    /// Created only for a CRC-verified END. The stream event retains the original receipt object
    /// so eviction or re-offer cannot redirect a suspended ingest's completion to a later waiter.
    package struct EndProof: Sendable {
        fileprivate let result: OffloadResult
        fileprivate let digest: String
        /// Kotlin's own values for this block. They ride on the END, because the block is read when its END is.
        fileprivate let basis: HistoryBasis?

        fileprivate static func digest(_ frame: [UInt8]) -> String {
            ChargeModelHash.sha256Hex(Data(frame).base64EncodedString())
        }
    }

    /// What the core banked from history since the session started, per stream.
    struct Tally: Sendable, Equatable {
        var hr = 0, rr = 0, gravity = 0, spo2 = 0, skinTemp = 0, resp = 0, events = 0, battery = 0
        var line: String {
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
        /// Set by `open` only. A session without archives takes no sync: what becomes no row would be nowhere.
        var archives: RawHistoryArchives?
        /// The sync that is running or was the last to run.
        var sync: Int64?
        /// Whether scoring waits for it.
        var watch = OffloadWatch()
        /// Lines for the strap log that no answer has taken along yet.
        var lines: [String] = []
        /// What straps said about their clocks and no store has yet, oldest first.
        var said: [(deviceId: String, clock: ClockRef)] = []
        /// Every registered WHOOP, archived ones included, in registry order: the union reads cover them all
        /// as Apple's `Repository.registeredWhoopIds` and Android's Room `rawWhoopSourceIds` do.
        var registeredWhoopIds: [String] = []
        var pendingOpen: OpenConfiguration?
        var resourceInstall: UUID?
        /// Per-generation session clock bound on store open (`DC-DUR-090`).
        var clock: GooseClock?
        /// Typed error from the most recent store open attempt (`DC-DUR-717`); nil when open succeeded.
        var lastOpenError: CoreStoreError?
        /// Active single-use Phase 2 commit permits invalidated immediately on timeout or handle retirement (Blocker 7).
        var activeCommitPermits: [HistoryCommitPermit] = []
        /// Replaces the daily pass in a test that has to hold one open.
        var analysisPassForTesting: (@MainActor @Sendable () async -> Void)?
    }
    private static let state = State()

    private enum ScopedClockBox {
        @TaskLocal static var override: GooseClock?
    }

    /// Active session clock (`P2-W1-D -> P2-W1-E` frozen contract): returns task-local scoped override when
    /// bound, else the active generation's session clock, else a live clock for the current writer generation.
    static var sessionClock: GooseClock {
        if let scoped = ScopedClockBox.override { return scoped }
        return state.lock.withLock {
            if let active = state.clock { return active }
            return GooseClock.live(sessionRevision: state.writerGeneration)
        }
    }

    static func captureClock() -> GooseClock.Snapshot {
        sessionClock.snapshot()
    }

    static func commitInstant() -> Date {
        sessionClock.commitInstant()
    }

    static func monotonicInstant() -> ContinuousClock.Instant {
        sessionClock.monotonicInstant()
    }

    static func withClock<T>(_ clock: GooseClock, _ body: () throws -> T) rethrows -> T {
        try ScopedClockBox.$override.withValue(clock, operation: body)
    }

    static func withClock<T>(_ clock: GooseClock, _ body: () async throws -> T) async rethrows -> T {
        try await ScopedClockBox.$override.withValue(clock, operation: body)
    }

    /// Typed failure from the most recent `start` / `open` store open attempt (`DC-DUR-717`).
    static var lastOpenError: CoreStoreError? {
        state.lock.withLock { state.lastOpenError }
    }

    /// Android installs resources and opens the writer through separate JNI calls. Only a
    /// completed install in this generation may supply the next open, never an active clock.
    struct OpenConfiguration: Sendable, Equatable {
        let generation: UInt64
        let install: UUID
        let sampleNowMs: Int64?
    }

    static func beginResourceInstall(sampleNowMs: Int64?) -> OpenConfiguration {
        state.lock.withLock {
            state.pendingOpen = nil
            let token = UUID()
            state.resourceInstall = token
            return OpenConfiguration(generation: state.writerGeneration, install: token, sampleNowMs: sampleNowMs)
        }
    }

    static func finishResourceInstall(_ configuration: OpenConfiguration) {
        state.lock.withLock {
            guard configuration.generation == state.writerGeneration, state.continuation == nil,
                  state.resourceInstall == configuration.install else { return }
            state.pendingOpen = configuration
        }
    }

    private static func makeSessionClock(sampleClockNowMs: Int64?, revision: UInt64) -> GooseClock {
        if let sampleClockNowMs {
            return GooseClock.sample(nowMs: sampleClockNowMs, sessionRevision: revision)
        }
        return GooseClock.live(sessionRevision: revision)
    }

    private static func ensureHooks() {
        CoreAnalysis.SessionHooks.configure(
            registeredWhoopIds: { ShadowSession.registeredWhoopIds },
            recordWitness: { witness, store, deviceId in
                ShadowSession.recordWitness(witness, store: store, deviceId: deviceId)
            },
            activeStore: { ShadowSession.storeAndPath?.store }
        )
    }

    /// Opens the core's store at `path` and starts the session for `deviceId`; a second call while one runs does
    /// nothing. Returns 0, or a negative value when the store cannot be opened. Blocks while the store opens.
    package static func start(path: String, deviceId: String, sampleNowMs: Int64? = nil) -> Int32 {
        switch startOpen(path: path, deviceId: deviceId, archives: nil, sampleNowMs: sampleNowMs) {
        case .success:
            return 0
        case .failure:
            return -1
        }
    }

    /// Typed store-open entry propagating `CoreStoreError` (such as `.migrationFailed`) instead of flattening to `-1` (`DC-DUR-717`).
    static func startResult(path: String, deviceId: String) -> Result<Void, CoreStoreError> {
        startOpen(path: path, deviceId: deviceId, archives: nil)
    }

    /// Typed archive-backed session open propagating `CoreStoreError` (`DC-DUR-717`).
    static func openResult(
        path: String,
        deviceId: String,
        archiveRoot: String,
        appVersion: String,
        calls: Int32
    ) -> Result<Void, CoreStoreError> {
        guard calls == strapCalls else {
            let err = CoreStoreError.incompatible("Incompatible strap call ABI version \(calls) (expected \(strapCalls))")
            state.lock.withLock { state.lastOpenError = err }
            return .failure(err)
        }
        guard archiveRoot.hasPrefix("/") else {
            let err = CoreStoreError.invalidArgument("Archive root must be an absolute path: \(archiveRoot)")
            state.lock.withLock { state.lastOpenError = err }
            return .failure(err)
        }
        let archives = RawHistoryArchives(root: URL(fileURLWithPath: archiveRoot, isDirectory: true))
        switch startOpen(path: path, deviceId: deviceId, archives: archives) {
        case .failure(let err):
            return .failure(err)
        case .success:
            guard state.lock.withLock({ state.archives?.root == archives.root }) else {
                let err = CoreStoreError.busy("ShadowSession is already running with different archives")
                state.lock.withLock { state.lastOpenError = err }
                return .failure(err)
            }
            send(.replay(appVersion: appVersion))
            return .success(())
        }
    }

    /// Encodes the typed store-open bridge response (`{"ok":true}` or `{"ok":false,"error":...,"cause":...}`) (`DC-DUR-717`).
    static func openBridgeResponse(
        path: String,
        deviceId: String,
        archiveRoot: String? = nil,
        appVersion: String = "",
        calls: Int32 = strapCalls
    ) -> String {
        struct Wire: Encodable {
            let ok: Bool
            let error: String?
            let cause: String?
        }
        let outcome: Result<Void, CoreStoreError>
        if let archiveRoot {
            outcome = openResult(path: path, deviceId: deviceId, archiveRoot: archiveRoot, appVersion: appVersion, calls: calls)
        } else {
            outcome = startResult(path: path, deviceId: deviceId)
        }
        switch outcome {
        case .success:
            return CoreRead.json(Wire(ok: true, error: nil, cause: nil))
        case .failure(let err):
            return CoreRead.json(Wire(ok: false, error: err.wireCode, cause: err.cause))
        }
    }

    private static func startOpen(
        path: String,
        deviceId: String,
        archives: RawHistoryArchives?,
        sampleNowMs: Int64? = nil
    ) -> Result<Void, CoreStoreError> {
        ensureHooks()
        state.lock.lock()
        let openingGeneration = state.writerGeneration
        let running = state.continuation != nil
        let sampleClockNowMs = sampleNowMs ?? state.pendingOpen?.sampleNowMs
        state.pendingOpen = nil
        state.resourceInstall = nil
        state.lock.unlock()
        if running {
            state.lock.withLock { state.lastOpenError = nil }
            return .success(())
        }
        let openingClock = makeSessionClock(sampleClockNowMs: sampleClockNowMs, revision: openingGeneration)
        let storeClock: @Sendable () -> Int64 = { openingClock.nowMs() }
        final class Box: @unchecked Sendable {
            var outcome: Result<WhoopStore, CoreStoreError> = .failure(.unavailable("Store open did not complete"))
        }
        let box = Box()
        let opened = DispatchSemaphore(value: 0)
        Task.detached {
            defer { opened.signal() }
            do {
                let store = try await WhoopStore(path: path, clockNowMs: storeClock)
                // Before anything asks for a day. Android has told its zone by then; without one UTC would be noted as a place.
                if HostTimeZone.isConfigured { await ZoneHistory.follow(in: store) }
                box.outcome = .success(store)
            } catch {
                box.outcome = .failure(CoreStoreError.classifyOpenFailure(error))
            }
        }
        opened.wait()
        let store: WhoopStore
        switch box.outcome {
        case .success(let openedStore):
            store = openedStore
        case .failure(let openError):
            state.lock.withLock { state.lastOpenError = openError }
            return .failure(openError)
        }
        let (stream, continuation) = AsyncStream<Event>.makeStream(bufferingPolicy: .unbounded)
        state.lock.lock()
        guard openingGeneration == state.writerGeneration else {
            let superseded = CoreStoreError.unavailable(
                "Writer generation changed during store open (expected \(openingGeneration), actual \(state.writerGeneration))"
            )
            state.lastOpenError = superseded
            state.lock.unlock()
            return .failure(superseded)
        }
        guard state.continuation == nil else {
            state.lastOpenError = nil
            state.lock.unlock()
            return .success(())
        }
        state.family = .whoop4
        state.continuation = continuation
        state.witness = nil
        state.store = store
        state.clock = openingClock
        state.lastOpenError = nil
        state.path = path
        state.deviceId = deviceId
        state.archives = archives
        state.sync = nil
        let watch = OffloadWatch()
        state.watch = watch
        state.lines = []
        state.tally = Tally()
        state.processed = 0
        let generation = state.writerGeneration
        state.lock.unlock()
        Task { @MainActor in
            await run(stream: stream, store: store, deviceId: deviceId, archives: archives, watch: watch,
                      generation: generation)
        }
        return .success(())
    }

    // MARK: - What a strap says about its clock

    /// Keeps it for the strap's records (`StrapTimes`). The app asks about the clock as soon as the strap is linked, and sets it right
    /// after. The strap never says the old time again, and the store may only be opening then. So it waits here, and the next sync
    /// keeps it.
    static func strapSaid(_ clock: ClockRef, from deviceId: String) async {
        let store: WhoopStore? = state.lock.withLock {
            state.said.append((deviceId: deviceId, clock: clock))
            return state.store
        }
        if let store { await keepWhatStrapsSaid(in: store) }
    }

    private static func keepWhatStrapsSaid(in store: WhoopStore) async {
        let waiting = state.lock.withLock {
            defer { state.said = [] }
            return state.said
        }
        var unkept = waiting
        for one in waiting {
            guard (try? await StrapTimes.hear([one.clock], from: one.deviceId, in: store)) != nil else { break }
            unkept.removeFirst()
        }
        if !unkept.isEmpty { state.lock.withLock { state.said = unkept + state.said } }
    }

    // MARK: - The history calls

    /// The shape of the calls from `open` to `syncEnd`. JNI checks neither the number nor the order of what crosses,
    /// so a library and an app that were not built together would exchange wrong values without a sound. Raise it
    /// here and in Kotlin (`SwiftCore.STRAP_CALLS`) with every change to one of these calls, and with a new one.
    package static let strapCalls: Int32 = 3

    /// Opens the store as `start` does, with one archive for each strap under `archiveRoot`, and reads again what an
    /// earlier version of the app could not. 0 when it is open. -1: the store does not open. -4: the app was built
    /// for other calls. -5: no folder was named. -6: the session runs already without these archives.
    package static func open(path: String, deviceId: String, archiveRoot: String, appVersion: String,
                             calls: Int32) -> Int32 {
        guard calls == strapCalls else {
            state.lock.withLock {
                state.lastOpenError = .incompatible("Incompatible strap call ABI version \(calls) (expected \(strapCalls))")
            }
            return -4
        }
        guard archiveRoot.hasPrefix("/") else {
            state.lock.withLock {
                state.lastOpenError = .invalidArgument("Archive root must be an absolute path: \(archiveRoot)")
            }
            return -5
        }
        let archives = RawHistoryArchives(root: URL(fileURLWithPath: archiveRoot, isDirectory: true))
        guard case .success = startOpen(path: path, deviceId: deviceId, archives: archives) else { return -1 }
        guard state.lock.withLock({ state.archives?.root == archives.root }) else {
            state.lock.withLock {
                state.lastOpenError = .busy("ShadowSession is already running with different archives")
            }
            return -6
        }
        send(.replay(appVersion: appVersion))
        return 0
    }

    /// The archives of the running session; nil when it was opened without.
    static var archives: RawHistoryArchives? {
        state.lock.withLock { state.continuation == nil ? nil : state.archives }
    }

    /// Starts sync `number`. Whatever ran before is over: its frames are refused from here on.
    package static func syncBegin(_ number: Int64, whoop5: Bool, continued: Bool, offWrist: Bool) -> Bool {
        let family = whoop5 ? DeviceFamily.whoop5 : .whoop4
        return state.lock.withLock {
            guard number > 0, state.archives != nil, let stream = state.continuation,
                  case .enqueued = stream.yield(.attemptBegin(number, continued, family: family, offWrist: offWrist))
            else { return false }
            state.scoped.retire()
            invalidateActiveCommitPermitsLocked()
            state.scoped.attempt = number
            state.attemptFamily = family
            state.sync = number
            state.watch.began()
            return true
        }
    }

    /// True while scoring waits for the strap (`OffloadWatch`). A score that is asked for meanwhile is answered `false` at
    /// once, and comes when it is over. Whoever has to show it asks again then.
    static var scoringWaits: Bool {
        state.lock.withLock { state.continuation != nil && state.watch.isRunning }
    }

    /// What a history frame turned out to be. The numbers cross to Kotlin.
    package enum FrameKind: Int32, Sendable {
        /// Not taken. The sync is over with it: a block with a hole in it must not be told.
        case refused = 0
        case record = 1
        /// It failed its check. It is taken all the same and goes to the archive with its block.
        case broken = 2
        case start = 3
        /// It closes a block. `syncAnswer` has what became of it.
        case end = 4
        /// The strap has nothing more to send in this sync. End it with `syncEnd`.
        case complete = 5
    }

    /// Sets or clears the wrap-safe circular ring range proof for active sync `number`.
    /// `readPointer < 0` clears `externalRange`; otherwise validates `readPointer`, `writePointer`,
    /// and `capacity` inside `UInt32` and `ExternalTrimRange` bounds (fail-closed `false`).
    package static func setExternalRange(_ number: Int64, readPointer: Int64,
                                         writePointer: Int64, capacity: Int64) -> Bool {
        let range: ExternalTrimRange?
        if readPointer < 0 {
            range = nil
        } else {
            guard writePointer >= 0, capacity > 0,
                  let r = UInt32(exactly: readPointer),
                  let w = UInt32(exactly: writePointer),
                  let c = UInt32(exactly: capacity),
                  let validated = ExternalTrimRange(readPointer: r, writePointer: w, capacity: c) else {
                return false
            }
            range = validated
        }
        return state.lock.withLock {
            guard number > 0, state.sync == number, state.scoped.attempt == number,
                  let stream = state.continuation,
                  case .enqueued = stream.yield(.attemptExternalRange(number, range)) else {
                return false
            }
            return true
        }
    }

    /// Takes one history frame of sync `number`, whatever it is. `block` counts the blocks of the sync and names the
    /// answer when the frame is an END; `basis` is what that block is judged by; `origin` carries the GATT channel
    /// provenance (defaulting fail-closed to `.unknown`). A nil frame is one that got lost on the way here. An empty
    /// one says that something came from the strap just here and became no frame (`Backfiller.take`).
    package static func syncFrame(_ number: Int64, block: Int64, frame: [UInt8]?, basis: HistoryBasis?,
                                  origin: StrapFrameOrigin = .unknown) -> FrameKind {
        state.lock.withLock {
            // A frame that is refused is one of the sync as well.
            if state.sync == number { state.watch.heard() }
            guard state.sync == number, state.scoped.attempt == number, let stream = state.continuation else {
                return .refused
            }
            if let frame, let kind = take(frame, block: block, basis: basis, origin: origin, for: number, into: stream) {
                return kind
            }
            state.scoped.retire()
            invalidateActiveCommitPermitsLocked()
            return .refused
        }
    }

    /// Nil when the frame could not be taken. Runs under the lock.
    private static func take(_ frame: [UInt8], block: Int64, basis: HistoryBasis?, origin: StrapFrameOrigin,
                             for number: Int64, into stream: AsyncStream<Event>.Continuation) -> FrameKind? {
        let parsed = parseFrame(frame, family: state.attemptFamily,
                                allowUnfamiliarHistoryWrapperRouting: origin == .dataChannel)
        var proof: EndProof?
        let kind: FrameKind
        switch HistoryStep(parsed, family: state.attemptFamily) {
        case .start: kind = .start
        case .complete: kind = .complete
        case .record: kind = parsed.ok ? .record : .broken
        case .end:
            guard let result = state.scoped.register(block) else { return nil }
            proof = EndProof(result: result, digest: EndProof.digest(frame), basis: basis)
            kind = .end
        }
        guard case .enqueued = stream.yield(.attemptFrame(number, frame, proof: proof, origin: origin)) else { return nil }
        return kind
    }

    /// Waits for what became of `block`. Never call it on the main thread. There is always an answer, and it has the
    /// bytes that tell the strap or the reason why not. A wait that runs out is a no for good, also when the block is
    /// stored later. The strap then sends it again, and its rows are there already.
    package static func syncAnswer(_ number: Int64, block: Int64, timeout: TimeInterval) -> HistoryBlockAnswer {
        let deadline = deadline(after: timeout)
        let entry: OffloadResult? = state.lock.withLock {
            state.sync == number && state.scoped.attempt == number ? state.scoped[block] : nil
        }
        let waited = entry?.ready.wait(timeout: deadline)
        return state.lock.withLock {
            var answer: HistoryBlockAnswer
            if state.sync != number || state.scoped.attempt != number {
                answer = HistoryBlockAnswer(heldBecause: .syncOver)
            } else if let entry, state.scoped[block] === entry {
                if waited == .timedOut, timeout > 0 { entry.finish(HistoryBlockAnswer(heldBecause: .tooLate)) }
                let reason: HistoryHeldReason = waited == .timedOut ? .tooLate : .syncOver
                answer = entry.answer ?? HistoryBlockAnswer(heldBecause: reason)
            } else {
                answer = HistoryBlockAnswer(heldBecause: .unknownBlock)
            }
            answer.log = takeLines()
            return answer
        }
    }

    /// Records ordered host confirmation that BOTH raw-archive durability (`rawDurable == true`) AND
    /// BLE ACK submission (`SENT`) succeeded for `(number, block, endData, digest)`.
    /// Fail-closed (`false`) on main thread, stale/mismatched sync, invalid arguments, declined/failed raw or BLE send,
    /// or timeout. Runs in arrival order on the session stream between blocks.
    package static func recordHostAckSubmitted(
        _ number: Int64,
        block: Int64,
        endData: [UInt8],
        digest: String,
        rawDurable: Bool,
        timeout: TimeInterval = 5
    ) -> Bool {
        guard !Thread.isMainThread,
              number > 0, block > 0,
              endData.count == 8,
              digest.count == 64,
              rawDurable,
              timeout >= 0 else {
            return false
        }
        final class Box: @unchecked Sendable { var accepted = false }
        let box = Box(), done = DispatchSemaphore(value: 0)
        let queued: Bool = state.lock.withLock {
            guard state.sync == number, state.scoped.attempt == number,
                  let stream = state.continuation,
                  case .enqueued = stream.yield(.attemptHostAckSubmitted(number, block, endData, digest, rawDurable) {
                      box.accepted = $0
                      done.signal()
                  }) else {
                return false
            }
            return true
        }
        guard queued, done.wait(timeout: deadline(after: timeout)) == .success else { return false }
        return box.accepted
    }

    /// Synchronously records an inbound stream/parse/queue loss event on active sync `number` in strict
    /// arrival order BEFORE any subsequent `syncFrame` / `syncAnswer` on that handle (Blocker 4).
    /// Clears any armed covered-receipt / pending Phase 2 state and latches `missed = true` so a following
    /// clock-changed empty END can NEVER create a covered candidate. Fails closed (`false`) on main thread,
    /// stale/mismatched sync, or timeout.
    package static func syncNoteLoss(_ number: Int64, block: Int64, timeout: TimeInterval = 5) -> Bool {
        guard !Thread.isMainThread, number > 0, block >= 0, timeout >= 0 else { return false }
        final class Box: @unchecked Sendable { var accepted = false }
        let box = Box(), done = DispatchSemaphore(value: 0)
        let queued: Bool = state.lock.withLock {
            guard state.sync == number, state.scoped.attempt == number,
                  let stream = state.continuation,
                  case .enqueued = stream.yield(.attemptNoteLoss(number, block) {
                      box.accepted = $0
                      done.signal()
                  }) else {
                return false
            }
            return true
        }
        guard queued, done.wait(timeout: deadline(after: timeout)) == .success else { return false }
        return box.accepted
    }

    /// Phase 2 of Android two-phase hold clearance (Blocker 6 generalized for BOTH covered-candidate AND
    /// ordinary hold clearances): confirms host ACK permission and provisional raw-archive durability for
    /// block `block` in active sync `number`, committing receipt + `strap_trim` + hold clearance atomically
    /// inside ONE SQLite transaction guarded by a single-use `HistoryCommitPermit` (Blocker 7) invalidated
    /// immediately on timeout or handle retirement. Fails closed (`.held(...)`) on any mismatch, stale handle,
    /// invalidated permit, or timeout.
    package static func confirmCandidateRawDurable(
        _ number: Int64,
        block: Int64,
        endData: [UInt8],
        digest: String,
        frameCount: Int,
        byteSize: Int64,
        rawSha256: String,
        timeout: TimeInterval,
        permit overridePermit: HistoryCommitPermit? = nil
    ) -> HistoryBlockAnswer {
        guard !Thread.isMainThread,
              number > 0, block > 0,
              endData.count == 8,
              digest.count == 64,
              frameCount >= 0, byteSize >= 0,
              timeout >= 0 else {
            overridePermit?.invalidate()
            return HistoryBlockAnswer(heldBecause: .rawNotStored)
        }
        let permit = overridePermit ?? HistoryCommitPermit()
        final class Box: @unchecked Sendable { var answer: HistoryBlockAnswer? }
        let box = Box(), done = DispatchSemaphore(value: 0)
        let queued: Bool = state.lock.withLock {
            guard state.sync == number, state.scoped.attempt == number,
                  let stream = state.continuation else {
                permit.invalidate()
                return false
            }
            state.activeCommitPermits.append(permit)
            guard case .enqueued = stream.yield(.attemptConfirmCandidateRawDurable(
                number, block, endData, digest, frameCount, byteSize, rawSha256, permit
            ) {
                box.answer = $0
                done.signal()
            }) else {
                permit.invalidate()
                state.activeCommitPermits.removeAll { $0 === permit }
                return false
            }
            return true
        }
        guard queued else {
            return state.lock.withLock {
                var ans = HistoryBlockAnswer(heldBecause: .syncOver)
                ans.log = takeLines()
                return ans
            }
        }
        let waited = done.wait(timeout: deadline(after: timeout))
        return state.lock.withLock {
            state.activeCommitPermits.removeAll { $0 === permit }
            var ans: HistoryBlockAnswer
            if waited != .success {
                // Blocker 7: immediately invalidate the permit on timeout so a late SQLite commit rolls back.
                permit.invalidate()
                ans = HistoryBlockAnswer(heldBecause: .tooLate)
            } else if state.sync != number || state.scoped.attempt != number {
                permit.invalidate()
                ans = HistoryBlockAnswer(heldBecause: .syncOver)
            } else {
                ans = box.answer ?? HistoryBlockAnswer(heldBecause: .rawNotStored)
            }
            ans.log = takeLines()
            return ans
        }
    }

    /// Ends sync `number` and gives its totals. Frames that wait in the queue are not read any more: their block was
    /// not told, so the strap has it. Nil when another sync has begun, when no session runs, or when the block that
    /// is being stored takes longer than `timeout`. Never call it on the main thread.
    package static func syncEnd(_ number: Int64, timeout: TimeInterval) -> HistorySyncAnswer? {
        final class Box: @unchecked Sendable { var answer: HistorySyncAnswer? }
        let box = Box(), done = DispatchSemaphore(value: 0)
        let asked: Bool = state.lock.withLock {
            guard state.sync == number, let stream = state.continuation else { return false }
            state.watch.ended()
            if state.scoped.attempt == number {
                state.scoped.retire()
                invalidateActiveCommitPermitsLocked()
            }
            guard case .enqueued = stream.yield(.syncEnded(number) { box.answer = $0; done.signal() }) else {
                return false
            }
            return true
        }
        guard asked, done.wait(timeout: deadline(after: timeout)) == .success, var answer = box.answer else { return nil }
        answer.log = state.lock.withLock { takeLines() }
        return answer
    }

    /// True iff a persisted strap sync hold currently exists in the open store for `deviceId`.
    /// Fails closed (`false`) on empty/whitespace `deviceId`, main thread, no open store, or timeout.
    package static func hasPersistedHold(deviceId: String, timeout: TimeInterval = 5) -> Bool {
        guard !Thread.isMainThread,
              !deviceId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              timeout >= 0 else {
            return false
        }
        let store: WhoopStore? = state.lock.withLock {
            guard state.continuation != nil else { return nil }
            return state.store
        }
        guard let store else { return false }
        final class Box: @unchecked Sendable { var hasHold = false }
        let box = Box(), done = DispatchSemaphore(value: 0)
        Task.detached {
            box.hasHold = (try? await store.hasPersistedStrapHold(for: deviceId)) ?? false
            done.signal()
        }
        guard done.wait(timeout: deadline(after: timeout)) == .success else { return false }
        return box.hasHold
    }

    /// User-confirmed manual recovery: clears ONLY the persisted strap sync hold for `deviceId` in ONE
    /// `fullfsync = ON` durable SQLite transaction. Fails closed (`false`) on empty/whitespace `deviceId`,
    /// main thread, no open store, when ANY sync handle is active for `deviceId`, when no hold exists, or on timeout.
    package static func clearPersistedHold(deviceId: String, timeout: TimeInterval = 5) -> Bool {
        guard !Thread.isMainThread,
              !deviceId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              timeout >= 0 else {
            return false
        }
        final class Box: @unchecked Sendable { var cleared = false }
        let box = Box(), done = DispatchSemaphore(value: 0)
        let queued: Bool = state.lock.withLock {
            guard let stream = state.continuation else { return false }
            // Refuse mid-transfer for this deviceId (active sync handle open).
            guard state.scoped.attempt == nil || state.deviceId != deviceId else { return false }
            guard case .enqueued = stream.yield(.clearPersistedHold(deviceId) {
                box.cleared = $0
                done.signal()
            }) else {
                return false
            }
            return true
        }
        guard queued, done.wait(timeout: deadline(after: timeout)) == .success else { return false }
        return box.cleared
    }

    /// Under the lock.
    private static func takeLines() -> [String] {
        defer { state.lines = [] }
        return state.lines
    }

    private static func note(_ line: String) { state.lock.withLock { state.lines.append(line) } }

    /// How often the strap changed its word about skin contact in the last day. Nil when it said none. Nobody knows yet
    /// whether a WHOOP ever says "no skin".
    private static func contactLine(_ store: WhoopStore, deviceId: String) async -> String? {
        let now = Int(clamping: store.clockNowMs() / 1_000)
        let said: [StandardHRContactSample]
        do {
            said = try await store.standardHRContacts(deviceId: deviceId, from: now - 86_400, to: now, limit: 100_000)
        } catch {
            return "Skin: contact history unavailable (\(CoreStoreError.classify(error).wireCode))"
        }
        guard !said.isEmpty else { return nil }
        func times(_ word: StandardHRContact) -> Int { said.filter { $0.contact == word }.count }
        return "Skin: in the last day the strap said \"skin\" \(times(.supportedDetected))x, "
            + "\"no skin\" \(times(.supportedNotDetected))x, \"cannot tell\" \(times(.unsupported))x"
    }

    /// Every WHOOP the store knows, retired ones too, decides whether the old archive can be read (`unread`).
    @MainActor
    private static func replay(_ archives: RawHistoryArchives, by appVersion: String, into store: WhoopStore,
                               active: String) async {
        do {
            let whoops = try store.deviceRegistry.all().filter(SourceIdentity.isWhoop)
            let done = try await archives.replay(into: store, by: appVersion, whoops: whoops.map(\.id), active: active)
            if done.rows > 0 { note("Backfill: retro-decoded \(done.rows) record(s) from the reject archive after an update.") }
            if done.failed > 0 { note("Backfill: \(done.failed) reject archive(s) could not be read again — will retry next launch.") }
        } catch {
            note("Backfill: the reject archives could not be looked through — will retry next launch.")
        }
    }

    /// Before the scores are made, so that such a night is in them.
    @MainActor
    private static func dateWhatWaits(in archives: RawHistoryArchives, into store: WhoopStore, active: String) async {
        do {
            let whoops = try store.deviceRegistry.all().filter(SourceIdentity.isWhoop)
            let done = try await archives.dateWhatWaits(into: store, whoops: whoops.map(\.id), active: active)
            if done.rows > 0 { note("Backfill: \(done.rows) record(s) that had no day have one now, by what the strap's clock has said.") }
            if done.failed > 0 { note("Backfill: the records without a day of \(done.failed) strap(s) could not be read again.") }
        } catch {
            note("Backfill: the records without a day could not be looked through.")
        }
    }

    /// Replaces the daily pass of the sessions started from now on; nil restores it.
    static func setAnalysisPassForTesting(_ pass: (@MainActor @Sendable () async -> Void)?) {
        state.lock.withLock { state.analysisPassForTesting = pass }
    }

    /// Queues one event. False means no consumer accepted it.
    @discardableResult
    package static func send(_ event: Event) -> Bool {
        state.lock.withLock {
            guard let stream = state.continuation else { return false }
            switch event {
            case .family(let five): state.family = five ? .whoop5 : .whoop4
            case .offloadBegin:
                state.scoped.retire()
                invalidateActiveCommitPermitsLocked()
            default: break
            }
            guard case .enqueued = stream.yield(event) else { return false }
            return true
        }
    }

    /// One result for one admitted request. Waiting never consults the session's diagnostic state.
    package final class AnalysisReceipt: @unchecked Sendable {
        private let ready = DispatchGroup()
        private var committed = false

        fileprivate init() { ready.enter() }
        fileprivate func finish(_ result: Bool) { committed = result; ready.leave() }

        package func wait() -> Bool {
            guard !Thread.isMainThread else { return false }
            ready.wait()
            return committed
        }
    }

    /// Each stream belongs to one store. Admission under the device-switch lock binds the pass to its owner.
    package static func queueAnalysis(owner: String, profile: CoreAnalysis.Profile, settings: CoreAnalysis.Settings,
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
    static func enqueueAnalysisAsync(owner: String, profile: CoreAnalysis.Profile,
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
    /// `closing` is for a store that is about to be replaced. Anybody else does not wait for a pass that the strap's
    /// history holds back.
    package static func awaitQueuedEvents(closing: Bool = true) -> Bool {
        guard !Thread.isMainThread else { return false }
        let completed = DispatchSemaphore(value: 0)
        state.lock.lock()
        guard let continuation = state.continuation else { state.lock.unlock(); return false }
        let queued = continuation.yield(.barrier(closing: closing) { completed.signal() })
        state.lock.unlock()
        guard case .enqueued = queued else { return false }
        completed.wait()
        return true
    }

    /// The history the core banked so far, and how many events it has worked through.
    static var tally: Tally {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.tally
    }

    /// A reader over the session's store for the screens (`CoreRead`); nil before a session started.
    package static var reader: StoreReader? {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.store.map {
            StoreReader(store: $0, activeDeviceId: state.deviceId, registeredWhoopIds: state.registeredWhoopIds)
        }
    }

    /// The active strap and every registered WHOOP, from Android's device registry. A changed active id also
    /// re-points the session's writers, in order with the frames already queued, so a strap switch inside one
    /// process files the new strap's frames, its scores and the screens' reads under the new id. Before a session
    /// starts only the registered ids are kept: `start` names the active strap. Nil registered ids keep the list.
    package static func setDevices(activeDeviceId: String, registeredWhoopIds: [String]?) {
        let active = activeDeviceId.trimmingCharacters(in: .whitespaces)
        let registered = registeredWhoopIds?.reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } }
        state.lock.lock()
        if let registered { state.registeredWhoopIds = registered }
        var continuation: AsyncStream<Event>.Continuation?
        if let running = state.continuation, !active.isEmpty, active != state.deviceId {
            state.witness = nil
            retireWriter()
            let pin = state.clock?.mode == .sample ? state.store?.clockNowMs() : nil
            state.clock = makeSessionClock(sampleClockNowMs: pin, revision: state.writerGeneration)
            state.deviceId = active
            continuation = running
        }
        // Yielded under the lock, so two switches reach the worker in the order they changed the id.
        continuation?.yield(.device(active))
        state.lock.unlock()
    }

    /// The active strap id the session files frames and reads under; empty before a session started.
    static var activeDeviceId: String {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.deviceId
    }

    /// All registered WHOOP ids currently tracked by the session.
    static var registeredWhoopIds: [String] {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.registeredWhoopIds
    }

    /// A closing generation cannot admit new requests through its retained store handle.
    static var storePort: CoreStorePort? {
        state.lock.withLock {
            guard state.continuation != nil, state.clock != nil, let store = state.store else { return nil }
            return CoreStorePort(store: store)
        }
    }

    /// The open store and the file it lives in, for the backup export and import; nil before a session started.
    package static var storeAndPath: (store: WhoopStore, path: String)? {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.store.map { ($0, state.path) }
    }

    private static func canonicalFilePath(_ path: String) -> String {
        URL(fileURLWithPath: path)
            .standardizedFileURL
            .resolvingSymlinksInPath()
            .standardizedFileURL
            .path
    }

    /// Returns the running session's store only when `path` resolves to the same canonical file path
    /// as the active session; returns `nil` when no session is running or when `path` names another file,
    /// so a pinned Sample clock is never transferred to an unrelated store.
    static func activeStore(forPath path: String) -> WhoopStore? {
        let trimmed = path.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed != ":memory:" else { return nil }
        let active: (store: WhoopStore, path: String)? = state.lock.withLock {
            guard state.continuation != nil,
                  let store = state.store,
                  !state.path.isEmpty,
                  state.path != ":memory:" else {
                return nil
            }
            return (store, state.path)
        }
        guard let active else { return nil }
        return canonicalFilePath(trimmed) == canonicalFilePath(active.path) ? active.store : nil
    }

    static func recordWitness(_ witness: CoreAnalysis.Witness, store: WhoopStore, deviceId: String) {
        state.lock.withLock {
            if state.store === store && state.deviceId == deviceId { state.witness = witness }
        }
    }

    static var analysisWitness: CoreAnalysis.Witness? { state.lock.withLock { state.witness } }

    /// Today’s aggregate scores from the last analysis.
    static var today: String? {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.today
    }

    static var processedEvents: Int {
        state.lock.lock(); defer { state.lock.unlock() }
        return state.processed
    }

    /// How many banked chunks are remembered; more than an offload acks between two Kotlin acks.
    static let bankedMemory = 256

    /// Must be called with `state.lock` held.
    private static func invalidateActiveCommitPermitsLocked() {
        for permit in state.activeCommitPermits {
            permit.invalidate()
        }
        state.activeCommitPermits.removeAll()
    }

    private static func retireWriter() {
        state.writerGeneration &+= 1
        state.scoped.retire()
        invalidateActiveCommitPermitsLocked()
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

    static func awaitBanked(endData: [UInt8], timeout: TimeInterval) -> Bool {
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
    package static func stop() {
        state.lock.lock()
        let continuation = state.continuation
        retireWriter()
        state.continuation = nil
        state.clock = nil
        state.lastOpenError = nil
        state.pendingOpen = nil
        state.resourceInstall = nil
        state.lock.unlock()
        continuation?.finish()
    }

    @MainActor
    private static func run(stream: AsyncStream<Event>, store: WhoopStore, deviceId: String,
                            archives: RawHistoryArchives?, watch: OffloadWatch, generation: UInt64) async {
        var generation = generation
        let collector = Collector(store: store, deviceId: deviceId)
        var deviceId = deviceId
        var attempt: Int64?
        var attemptFamily = DeviceFamily.whoop4
        /// The sync whose totals the Backfiller has.
        var counted: Int64?
        // Nil without archives: there is no answer then that would take the lines along.
        let log: ((String) -> Void)? = archives == nil ? nil : { note($0) }
        let backfiller = Backfiller(
            store: store, deviceId: deviceId,
            // The Kotlin client owns the link and sends the ack. The Backfiller calls this only after the chunk is
            // persisted and its cursor set, so it marks the chunk banked; `awaitBanked` lets Kotlin hold its ack
            // until then (Android plan E-4, the safe-trim rule).
            ackTrim: { _, token in
                state.lock.withLock {
                    guard state.writerGeneration == generation else { return }
                    if let attempt, state.scoped.attempt != attempt { return }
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
            },
            log: log,
            archives: archives)
        backfiller.deferCandidateClearanceUntilHostRawConfirmed = true
        let passForTesting = state.lock.withLock { state.analysisPassForTesting }
        // While the strap is handing history over, the daily pass waits: it would otherwise hold this actor
        // for longer than the client waits for a chunk to be banked (#53, finding 1).
        let analyses = AnalysisRuns(hold: { watch.isRunning }) { request in
            var settings = request.settings
            if let archives { await dateWhatWaits(in: archives, into: store, active: request.deviceId) }
            // Of now, or of before the app last ended. A day that did not change is not scored again.
            let unscored = try? await RawHistoryArchives.unscored(in: store)
            if unscored != nil { settings.historyRescore = true }
            if let passForTesting {
                await passForTesting()
                request.completions.forEach { $0(false) }
                return
            }
            let registered = ShadowSession.registeredWhoopIds
            let result = await CoreAnalysis.runWithOutcome(store: store, deviceId: request.deviceId, profile: request.profile,
                                                          settings: settings, days: request.days, registeredWhoopIds: registered)
            if let unscored, result.completion != .incomplete { try? await RawHistoryArchives.areScored(unscored, in: store) }
            state.lock.withLock {
                if state.store === store && state.deviceId == request.deviceId {
                    state.today = result.today?.line ?? "no computed row for today"
                }
            }
            request.completions.forEach { $0(result.committed) }
        }
        CoreAnalysis.Background.rests { [weak analyses] in analyses?.holds ?? false }
        var family = DeviceFamily.whoop4
        func retire() {
            backfiller.linkEnded()
            backfiller.timeoutFired()
            attempt = nil
        }
        for await event in stream {
            switch event {
            case .family(let whoop5):
                family = whoop5 ? .whoop5 : .whoop4
                collector.family = family
            case .clock(let device, let wall):
                // For the strap's own answer about its clock, and no guess. The phone does not send one: the core has it from
                // `clock.answer`.
                backfiller.clockRef = ClockRef(device: device, wall: wall)
            case .live(let frame, let receivedAt):
                collector.ingest(frame, receivedAt: receivedAt)
            case .standard(let reading):
                collector.noteContact(of: reading)
            case .syncEnded(let id, let reply):
                if attempt == id { retire() }
                if counted == id, log != nil { backfiller.linesAtEnd().forEach(note) }
                // A sync that ended before its first frame was read never reached the Backfiller.
                reply(counted == id ? backfiller.syncAnswer : HistorySyncAnswer())
            case .clearPersistedHold(let targetDeviceId, let reply):
                let isActiveForTarget = (attempt != nil && deviceId == targetDeviceId)
                    || state.lock.withLock({ state.scoped.attempt != nil && state.deviceId == targetDeviceId })
                guard !isActiveForTarget else {
                    reply(false)
                    continue
                }
                let cleared = (try? await store.clearPersistedStrapHoldAtomically(for: targetDeviceId)) ?? false
                if cleared { note("Backfill: manual_sync_hold_cleared") }
                reply(cleared)
            case .replay(let appVersion):
                await keepWhatStrapsSaid(in: store)
                if let archives { await replay(archives, by: appVersion, into: store, active: deviceId) }
            case .attemptBegin(let id, let continued, let named, let offWrist):
                retire()
                guard state.lock.withLock({ state.scoped.attempt == id }) else { continue }
                attempt = id
                counted = id
                attemptFamily = named
                if watch.isRunning { analyses.strapBegan() }
                await keepWhatStrapsSaid(in: store)
                // Here, because the answer about the first block takes the line along into the strap log.
                if let log, let line = await contactLine(store, deviceId: deviceId) { log(line) }
                backfiller.begin(family: attemptFamily, continuedAfterRows: continued, strapOffWrist: offWrist)
            case .attemptExternalRange(let id, let range):
                guard attempt == id, state.lock.withLock({ state.scoped.attempt == id }) else { continue }
                backfiller.recordFreshExternalRange(range)
            case .attemptNoteLoss(let id, _, let reply):
                guard attempt == id, state.lock.withLock({ state.scoped.attempt == id }) else {
                    reply(false)
                    continue
                }
                backfiller.frameMissed()
                reply(true)
            case .attemptHostAckSubmitted(let id, let block, let endData, let digest, let rawDurable, let reply):
                guard attempt == id, state.lock.withLock({ state.scoped.attempt == id }) else {
                    reply(false)
                    continue
                }
                let accepted = backfiller.confirmHostAckSubmitted(
                    sequence: Int(block),
                    digest: digest,
                    end: endData,
                    rawDurable: rawDurable
                )
                reply(accepted)
            case .attemptConfirmCandidateRawDurable(let id, let block, let endData, let digest, let frameCount, let byteSize, let rawSha256, let permit, let reply):
                guard attempt == id, state.lock.withLock({ state.scoped.attempt == id }), permit.isValid else {
                    permit.invalidate()
                    reply(HistoryBlockAnswer(heldBecause: .syncOver))
                    continue
                }
                let confirmed = await backfiller.confirmPendingCandidateClearance(
                    sequence: Int(block),
                    end: endData,
                    digest: digest,
                    frameCount: frameCount,
                    byteSize: byteSize,
                    rawSha256: rawSha256,
                    permit: permit
                )
                reply(confirmed)
            case .attemptFrame(let id, let frame, let proof, let origin):
                guard attempt == id, state.lock.withLock({ state.scoped.attempt == id }) else { continue }
                if let proof {
                    guard proof.digest == EndProof.digest(frame) else {
                        state.lock.withLock { proof.result.finish(false) }
                        continue
                    }
                    if let basis = proof.basis { backfiller.judge(by: basis) }
                }
                let answer = await backfiller.take(frame, origin: origin)
                if let proof {
                    state.lock.withLock {
                        if let answer { proof.result.finish(answer) } else { proof.result.finish(false) }
                    }
                }
            case .offloadBegin(let continued):
                retire()
                counted = nil
                backfiller.begin(family: family, continuedAfterRows: continued)
            case .offload(let frame):
                guard attempt == nil else { continue }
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
            case .barrier(let closing, let completed):
                analyses.whenSettled(closing: closing, completed)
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

#if !os(Android)
extension ShadowSession {
    /// GooseiOS (`GooseCoreReader`, R6-06-00): points `CoreCall`'s reads at a store the app already opened, with no
    /// writer session, so iOS keeps one pool per file. Compiled out of libNoopCore.so.
    static func attachReader(store: WhoopStore, path: String, deviceId: String) {
        ensureHooks()
        let storeClock = store.clockNowMs
        state.lock.lock(); defer { state.lock.unlock() }
        state.store = store
        state.clock = GooseClock(
            now: { Date(timeIntervalSince1970: Double(storeClock()) / 1_000.0) },
            zone: GooseClock.defaultHostZone,
            source: .live,
            sessionRevision: state.writerGeneration,
            mode: .live
        )
        state.lastOpenError = nil
        state.path = path
        state.deviceId = deviceId
        // The last store's diagnostics are not this store's.
        state.witness = nil
        state.today = nil
    }

    /// Lets go of the attached store (GooseiOS tests, after their temporary store).
    package static func detachReader() {
        state.lock.lock(); defer { state.lock.unlock() }
        state.store = nil
        state.clock = nil
        state.lastOpenError = nil
        state.path = ""
        state.deviceId = ""
        state.witness = nil
        state.today = nil
    }
}
#endif
