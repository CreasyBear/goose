import Foundation
import GooseScreens
import Observation
import WhoopProtocol
import WhoopStore

/// One per BLEManager. The only input is the manager's existing, reassembled notification stream.
@MainActor @Observable
final class MGECGRecordingOwner: ECGRecordingOwner {
    typealias Stream = AsyncThrowingStream<GooseScreens.ECGRead.Capture, Error>
    typealias Command = EcgControlPlan.Command
    struct Link: Equatable {
        let peripheral: UUID
        let generation: Int

        init?(peripheral: UUID, generation: Int, variant: Whoop5Variant, encrypted: Bool, proven: Bool) {
            guard variant.isMG, encrypted, proven else { return nil }
            self.peripheral = peripheral
            self.generation = generation
        }
    }
    struct Lease: Equatable {
        let device: String
        let writer: UInt64
    }
    private struct PacketID: Equatable {
        let sequence: UInt32
        let seconds: UInt32
        let subseconds: UInt16

        init(_ packet: LabradorR17) {
            sequence = packet.sequence
            seconds = packet.strapSeconds
            subseconds = packet.subseconds
        }
    }
    private struct Approval {
        let id: UUID
        let link: Link
        let lease: Lease
        let priorTerminal: PacketID?
        let current: () -> Bool
    }
    private struct Stop {
        let link: Link
        var outstanding: [EcgCommandAcknowledgement]
        var quietSince: TimeInterval?
    }

    private let link: () -> Link?
    private let lease: () -> Lease?
    private let linkedDeviceMatches: () -> Bool
    private let write: (Command) -> UInt8?
    private let save: (Lease, EcgReadingRow, [EcgReadingPacketRow]) async throws -> Void
    private let now: () -> TimeInterval
    private let marker: (UUID) -> URL
    private var approval: Approval?
    // Keep the source guard and the repeated terminal's identity, never the trace or permission to start.
    private var retryOffer: (original: Approval, terminal: PacketID)?
    private var active: Approval?
    private var continuation: Stream.Continuation?
    private var reading = EcgReadingState()
    private var pending: EcgCommandAcknowledgement?
    private var commands: [Command] = []
    private var startedAt = 0
    private var deadline: TimeInterval = 0
    private var stop: Stop?
    private var inspected: Link?
    private var needsStop = false
    private var ticker: Task<Void, Never>?
    private var saving: Task<Void, Never>?
    private var completion = EcgReadingCompletion()
    private var result: GooseScreens.ECGRead.Capture?

    init(link: @escaping () -> Link?, lease: @escaping () -> Lease?,
         linkedDeviceMatches: @escaping () -> Bool,
         write: @escaping (Command) -> UInt8?,
         save: @escaping (Lease, EcgReadingRow, [EcgReadingPacketRow]) async throws -> Void,
         now: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
         marker: @escaping (UUID) -> URL = {
             URL.applicationSupportDirectory.appendingPathComponent("ecg-stop-\($0.uuidString)")
         }) {
        self.link = link
        self.lease = lease
        self.linkedDeviceMatches = linkedDeviceMatches
        self.write = write
        self.save = save
        self.now = now
        self.marker = marker
    }

    var blocksTransfer: Bool { active != nil || stop != nil || needsStop }

    var capability: GooseScreens.ECGRead.Capability {
        guard let current = link(), inspected == current else {
            return .unavailable("Connect a fully paired MG clasp to record.")
        }
        guard !needsStop else { return .unavailable("Waiting to confirm the clasp stopped. Reconnect if needed.") }
        guard !blocksTransfer, lease() != nil else { return .unavailable("Wait for the current strap transfer to finish.") }
        return .ready
    }

    func canRetry(after id: UUID) -> Bool {
        guard active == nil, let offer = retryOffer, offer.original.id == id else { return false }
        return valid(offer.original)
    }

    /// One explicit consent, bound to this link, source generation, writer and recording only.
    func approve(id: UUID, retryOf first: UUID? = nil, whileCurrent current: @escaping () -> Bool) {
        guard active == nil else { return }
        let offer = retryOffer
        retryOffer = nil
        approval = nil
        guard current(), capability == .ready, let link = link(), let lease = lease() else { return }
        if let first {
            guard let offer, offer.original.id == first, id != first, valid(offer.original) else { return }
            approval = Approval(id: id, link: link, lease: lease, priorTerminal: offer.terminal,
                                current: { offer.original.current() && current() })
        } else {
            approval = Approval(id: id, link: link, lease: lease, priorTerminal: nil, current: current)
        }
    }

    private func valid(_ grant: Approval) -> Bool {
        grant.current() && grant.link == link() && grant.lease == lease()
    }

    func start(id: UUID) throws -> Stream {
        guard let grant = approval, grant.id == id else { throw GooseWriterAdmission.Refusal.stale }
        approval = nil
        guard !Task.isCancelled, valid(grant), capability == .ready, linkedDeviceMatches() else {
            throw GooseWriterAdmission.Refusal.stale
        }
        // Persist the obligation BEFORE the first ON. A later link can only send OFF to the same peripheral.
        try GooseDisk.replace(marker(grant.link.peripheral), with: Data([1]))
        needsStop = true
        active = grant
        completion.begin()
        result = nil
        reading = EcgReadingState(retriesUsed: grant.priorTerminal == nil ? 0 : 1)
        startedAt = Int(Date().timeIntervalSince1970)
        deadline = now() + 45
        let (stream, sink) = Stream.makeStream()
        continuation = sink
        sink.onTermination = { @Sendable [weak self] reason in
            guard case .cancelled = reason else { return }
            Task { @MainActor in self?.cancel(id: id) }
        }
        sink.yield(.waiting)
        commands = EcgControlPlan.startWithoutWristChange
        advance()
        watch()
        return stream
    }

    func cancel(id: UUID) {
        if retryOffer?.original.id == id { retryOffer = nil }
        if approval?.id == id { approval = nil }
        guard active?.id == id else { return }
        continuation?.finish()
        continuation = nil
        saving?.cancel()
        finish(.failed("Recording cancelled."))
    }

    func sourceEnding() {
        retryOffer = nil
        if let id = approval?.id { cancel(id: id) }
        if let id = active?.id { cancel(id: id) }
    }

    /// Called after BLE link transitions, including attestation and notification activation.
    func reconcile() {
        let current = link()
        if let offer = retryOffer, !valid(offer.original) { retryOffer = nil }
        if let grant = approval, !valid(grant) { approval = nil }
        if let grant = active, !valid(grant) {
            saving?.cancel()
            finish(.failed("The strap connection changed."))
        }
        guard inspected != current else { return }
        if stop != nil { completeStop(false) }
        inspected = current
        needsStop = false
        guard let current else { return }
        do {
            let saved = try Data(contentsOf: marker(current.peripheral))
            needsStop = true
            if saved == Data([1]) { stopClasp(current) }
        } catch CocoaError.fileReadNoSuchFile {
            needsStop = false
        } catch {
            // No command (even OFF) on a corrupt or unreadable marker.
            needsStop = true
        }
    }

    private func advance() {
        guard let grant = active, !completion.finishing else { return }
        while !commands.isEmpty {
            let command = commands.removeFirst()
            guard valid(grant), let sequence = write(command) else {
                finish(.failed("Could not start the clasp."))
                return
            }
            // The history abort immediately precedes START or RESTART. It isn't a Labrador request.
            if command.opcode != WhoopCommand.abortHistoricalTransmits.rawValue {
                pending = .init(opcode: command.opcode, sequence: sequence, now: now())
                return
            }
        }
    }

    func receive(_ frame: [UInt8]) {
        guard active != nil || stop != nil else { return }
        reconcile()
        let time = now()
        if var proof = stop {
            guard proof.link == link() else { return }
            if Whoop5Ecg.r17FromFrame(frame) != nil { proof.quietSince = time }
            for (index, ack) in proof.outstanding.enumerated() {
                guard let answer = ack.resolve(frame: frame, now: time) else { continue }
                guard answer == .accepted else { completeStop(false); return }
                proof.outstanding.remove(at: index)
                if proof.outstanding.isEmpty { proof.quietSince = time }
                break
            }
            stop = proof
            return
        }
        guard let grant = active, !completion.finishing, valid(grant) else { return }
        guard time < deadline else { finish(.failed("Recording timed out.")); return }
        if let pending {
            guard let answer = pending.resolve(frame: frame, now: time) else { return }
            guard answer == .accepted else { finish(.failed("The clasp did not confirm recording.")); return }
            self.pending = nil
            advance()
            return
        }
        guard let packet = Whoop5Ecg.r17FromFrame(frame) else { return }
        // A repeated terminal cannot open a new window. The reducer clears its window
        // on the first inconclusive verdict, so check for samples before that step.
        if packet.isTerminal && (reading.previous == nil || grant.priorTerminal == PacketID(packet)) { return }
        let hasTrace = packet.isTerminal && (!packet.samples.isEmpty || reading.accepted.contains { !$0.samples.isEmpty })
        let step = reading.reduce(packet)
        reading = step.state
        for effect in step.effects {
            switch effect {
            case .clear:
                if reading.previous == nil { continuation?.yield(.waiting) }
            case .sendRestart:
                commands = EcgControlPlan.restart
                advance()
            case .fail: finish(.failed("Contact lost. Try again."))
            case .terminal(let outcome):
                if outcome.kind == .inconclusiveOfferRetry && hasTrace {
                    retryOffer = (grant, PacketID(packet))
                    finish(.retryAvailable)
                } else {
                    terminal(outcome, grant)
                }
            }
        }
        if !completion.finishing, let last = reading.previous {
            let seconds = EcgWindowStats(reading.accepted).sampleCount / EcgReadingRow.sampleRateHz
            continuation?.yield(.recording(seconds: seconds, bpm: last.liveHR == 0 ? nil : Int(last.liveHR)))
        }
    }

    private func terminal(_ outcome: EcgTerminalOutcome, _ grant: Approval) {
        let stats = EcgWindowStats(reading.accepted)
        guard outcome.kind == .completed || outcome.kind == .inconclusiveFinal, stats.sampleCount > 0 else {
            finish(.failed("No readable trace. Try again."))
            return
        }
        let last = outcome.terminal
        let row = EcgReadingRow(
            id: grant.id.uuidString, deviceId: grant.lease.device, wrist: "unknown",
            startTs: startedAt, endTs: Int(Date().timeIntervalSince1970), strapTerminalTs: Int(last.strapSeconds),
            resultCode: Int(last.arrhythmiaCheckResultRaw), category: outcome.savedCategory.rawValue,
            averageHr: last.averageHR == 0 ? nil : Int(last.averageHR), variabilityRaw: last.variabilityRaw.map(Int.init),
            quality: Int(last.signalQualityRaw), unreadableMask: Int(last.unreadable.raw),
            interruptions: reading.interruptions, sampleCount: stats.sampleCount, missingSegments: stats.missingSegments,
            status: outcome.kind == .completed ? "completed" : "inconclusive")
        let packets = reading.accepted.map {
            EcgReadingPacketRow(sequence: Int($0.sequence), strapSeconds: $0.isPlaceholder ? nil : Int($0.strapSeconds),
                                strapSubseconds: $0.isPlaceholder ? nil : Int($0.strapSubseconds),
                                isPlaceholder: $0.isPlaceholder, samples: $0.samples)
        }
        let generation = completion.generation
        completion.beginSave()
        finish(nil)
        saving = Task { [weak self] in
            guard let self else { return }
            do {
                try Task.checkCancellation()
                guard valid(grant) else { throw GooseWriterAdmission.Refusal.stale }
                try await save(grant.lease, row, packets)
                try Task.checkCancellation()
                guard valid(grant) else { throw GooseWriterAdmission.Refusal.stale }
                result = .saved
            } catch {
                result = .failed("Could not confirm the recording was saved.")
            }
            guard completion.saved(generation) else { return }
            saving = nil
            publish()
        }
    }

    private func finish(_ update: GooseScreens.ECGRead.Capture?) {
        guard let grant = active, completion.requestFinish() else { return }
        result = update
        commands = []
        pending = nil
        reading = EcgReadingState()
        stopClasp(grant.link)
    }

    private func stopClasp(_ original: Link) {
        guard original == link() else { completeStop(false); return }
        var acks: [EcgCommandAcknowledgement] = []
        for command in EcgControlPlan.cleanup {
            // Attempt every OFF even if an earlier dispatch failed.
            if let sequence = write(command) {
                acks.append(.init(opcode: command.opcode, sequence: sequence, now: now()))
            }
        }
        guard acks.count == EcgControlPlan.cleanup.count else { completeStop(false); return }
        stop = Stop(link: original, outstanding: acks)
        watch()
    }

    private func completeStop(_ verified: Bool) {
        if verified, let stop, stop.link == link() {
            do {
                try FileManager.default.removeItem(at: marker(stop.link.peripheral))
                needsStop = false
            } catch { needsStop = true }
        }
        stop = nil
        completion.cleanedUp(completion.generation, success: verified && !needsStop)
        publish()
    }

    private func publish() {
        guard let grant = active, completion.canPublish, let result else { return }
        if completion.cleanupSucceeded != true {
            retryOffer = nil
            continuation?.yield(.failed("Clasp stop unconfirmed. Reconnect the strap before recording again."))
        } else if result == .retryAvailable {
            if retryOffer != nil, valid(grant), linkedDeviceMatches(), let continuation {
                if case .terminated = continuation.yield(result) { retryOffer = nil }
            } else {
                retryOffer = nil
                continuation?.yield(.failed("The recording source changed."))
            }
        } else if result == .saved && !valid(grant) {
            continuation?.yield(.failed("The recording source changed."))
        } else {
            continuation?.yield(result)
        }
        continuation?.finish()
        continuation = nil
        active = nil
    }

    private func watch() {
        guard ticker == nil else { return }
        ticker = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(250))
                guard let self else { return }
                tick()
                if active == nil && stop == nil { ticker = nil; return }
            }
        }
    }

    func tick() {
        reconcile()
        let time = now()
        if let stop {
            if stop.outstanding.contains(where: { time >= $0.deadline }) {
                completeStop(false)
            } else if stop.outstanding.isEmpty, let quiet = stop.quietSince, time - quiet >= 10 {
                completeStop(true)
            }
        } else if let pending, time >= pending.deadline {
            finish(.failed("The clasp did not respond."))
        } else if time >= deadline {
            finish(.failed("Recording timed out."))
        }
    }
}
